import { readFileSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import {
  ANDROID_NETWORK_FILE,
  isAndroidOnline,
  readAndroidNetwork,
} from '@core/download/android-network'
import type { EventBus } from '@core/events/event-bus'
import { withMediaToolFetch } from '@core/media/media-tool-fetch'
import type { PluginHost } from '@core/plugin/host/plugin-host'
import { PluginNetworkError } from '@core/plugin/network/plugin-network-error'
import type { PluginRegistry } from '@core/plugin/plugin-registry'
import type { RegistryClient } from '@core/plugin/registry/registry-client'
import type { PluginSecurityService } from '@core/plugin/security/security-service'
import {
  BuiltinUpdater,
  type BuiltinUpdaterLifecycleSink,
} from '@core/plugin/update/builtin-updater'
import type { SettingsManager } from '@core/settings/settings-manager'
import { CompletionShutdownController } from '@core/task/completion-shutdown-controller'
import { NetworkMonitor } from '@motrix/nat'
import { AppError, DownloadErrorCode, ErrorCode } from '@shared/errors'
import { type CommandChannel, Commands } from '@shared/protocol/commands'
import { Events } from '@shared/protocol/events'
import { Queries } from '@shared/protocol/queries'
import { completionShutdownRequestSchema } from '@shared/schemas/completion-shutdown'
import { REGISTRY_PLUGIN_ID_RE } from '@shared/schemas/registry'
import {
  type AppNotification,
  NotificationKinds,
} from '@shared/types/notification'
import type { AndroidStats, GlobalStats } from '@shared/types/stats'
import {
  type DownloadTask,
  TaskStatus,
  TransitionPhase,
} from '@shared/types/task'
import {
  type BulkTaskCommandResult,
  canPause,
  canResume,
} from '@shared/types/task-actions'
import type { TaskOccurrence } from '@shared/types/task-occurrence'
import { z } from 'zod'
import { NatCommandHandlers } from '../main/ipc/nat-commands'
import { createYtdlpInstallation } from '../main/media/ytdlp-installation'
import { createNatManager } from '../main/nat/nat-manager-factory'

/**
 * Desktop features that the headless server leaves out, for Motrix on Android:
 * router port mapping, the managed yt-dlp, updates of built-in plugins, system
 * notifications and an action after the last download.
 * The implementations are the desktop app's own; only the wiring is new, and
 * what a phone does while it has no network.
 */

/** Empty on mobile data, where there is no router to ask. */
function readRoute() {
  const { route } = readAndroidNetwork()
  if (!route) return { gatewayIp: '', internalIp: '', hash: '' }
  return {
    gatewayIp: route.gateway,
    internalIp: route.address,
    hash: `${route.gateway}|${route.address}`,
  }
}

export const androidQueryHandlers = {
  [Queries.GetSystemProxy]: async () => readAndroidNetwork().proxy ?? null,
  [Queries.GetSystemAccentColor]: async () =>
    process.env.MOTRIX_ANDROID_ACCENT ?? null,
}

/** A download may fail long before the phone notices that its network is gone. */
const LATE = 10 * 60_000
/** At first not everything works in a new network. */
const FRESH = 60_000
const PAUSE = 10_000

/**
 * A phone changes and loses its network all the time: on the way out, in a
 * tunnel, when a VPN starts. Pauses the downloads until there is a network
 * again. Then goes on with them, and with those that failed because of it.
 */
export function createAndroidWaiting(deps: {
  eventBus: EventBus
  getTasks: () => DownloadTask[]
  run: (command: CommandChannel, payload: unknown) => Promise<unknown>
  userDataDir: string
  onCheck: () => void
  onError: (error: unknown) => void
}) {
  const { eventBus, getTasks, run } = deps
  const startedAt = Date.now()
  const file = path.join(deps.userDataDir, 'waiting-for-network.json')
  /** The downloads, with the network they had at the end. */
  const waiting = new Map<string, { at: number; network: string }>()
  let saved = '[]'
  let started = false
  let checking = false
  let timer: NodeJS.Timeout | undefined

  const isFresh = () => {
    const changedAt = statSync(ANDROID_NETWORK_FILE ?? '', {
      throwIfNoEntry: false,
    })?.mtimeMs
    return (
      changedAt !== undefined &&
      changedAt > startedAt &&
      Date.now() - changedAt < FRESH
    )
  }
  const save = () => {
    const next = JSON.stringify([...waiting.keys()])
    if (next !== saved) writeFileSync(file, next)
    saved = next
  }
  const goOn = async (
    command: CommandChannel,
    ids: string[],
    network: string
  ) => {
    if (ids.length === 0) return
    for (const id of ids) waiting.delete(id)
    const result = (await run(command, ids)) as BulkTaskCommandResult
    for (const { taskId } of result.failed)
      waiting.set(taskId, { at: Date.now(), network })
  }
  const check = async () => {
    const tasks = getTasks()
    const active = tasks.filter(canPause).map((task) => task.id)
    if (active.length + waiting.size === 0) return
    const current = readAndroidNetwork()
    const now = Date.now()
    if (!isAndroidOnline(current)) {
      for (const id of [...waiting.keys(), ...active])
        waiting.set(id, { at: now, network: '' })
      save()
      if (active.length > 0) await run(Commands.PauseTasks, active)
      return
    }
    const network = JSON.stringify(current)
    const paused: string[] = []
    const failed: string[] = []
    for (const [id, end] of waiting) {
      const task = tasks.find((candidate) => candidate.id === id)
      const hasFailed = task?.status === TaskStatus.Error
      if (!task || !(hasFailed || canResume(task))) waiting.delete(id)
      else if (hasFailed && current.internet === 'no') continue
      else if (network !== end.network || (isFresh() && now - end.at > PAUSE))
        (hasFailed ? failed : paused).push(id)
      else if (now - end.at > LATE) waiting.delete(id)
    }
    await goOn(Commands.ResumeTasks, paused, network)
    await goOn(Commands.RetryTasks, failed, network)
    save()
  }
  const wake = () => {
    if (!started || checking) return
    checking = true
    check()
      .catch(deps.onError)
      .finally(() => {
        checking = false
        deps.onCheck()
        clearTimeout(timer)
        if (started && waiting.size > 0) timer = setTimeout(wake, 1_000)
      })
  }
  const getState = (): Pick<AndroidStats, 'offlineTasks' | 'waitsFor'> => {
    const network = waiting.size > 0 ? readAndroidNetwork() : {}
    const soon =
      !isAndroidOnline(network) || network.internet === 'no' || isFresh()
    return {
      offlineTasks: soon ? [...waiting.keys()] : [],
      waitsFor: network.hold ? 'wifi' : 'internet',
    }
  }
  eventBus.on(Events.TaskUpdated, wake)
  return {
    getState,
    has: (taskId: string) => waiting.has(taskId),
    /** Whether a failed download goes on by itself, or already did. */
    goesOn: (taskId: string) =>
      getState().offlineTasks.includes(taskId) ||
      getTasks().find((task) => task.id === taskId)?.status !==
        TaskStatus.Error,
    consume: async (occurrence: TaskOccurrence) => {
      if (
        occurrence.type !== 'terminal' ||
        occurrence.toStatus !== TaskStatus.Error ||
        occurrence.cause === 'user-cancel' ||
        occurrence.createdAt < startedAt
      )
        return
      const current = readAndroidNetwork()
      const online = isAndroidOnline(current)
      const code = occurrence.errorGroup?.errorCode
      if (
        code !== DownloadErrorCode.NetworkError &&
        code !== DownloadErrorCode.Timeout &&
        (online || code !== DownloadErrorCode.Unknown)
      )
        return
      waiting.set(occurrence.taskId, {
        at: Date.now(),
        network: online ? JSON.stringify(current) : '',
      })
      save()
      if (online) eventBus.emit(Events.AndroidConnectionLost)
      wake()
    },
    /** After the downloads of the last time are back in the list. */
    start() {
      started = true
      try {
        saved = readFileSync(file, 'utf8')
        for (const id of z.array(z.string()).parse(JSON.parse(saved)))
          waiting.set(id, { at: Date.now(), network: '' })
      } catch {
        // Nothing waited.
      }
      wake()
    },
    stop() {
      started = false
      clearTimeout(timer)
    },
    commandHandlers: {
      [Commands.PauseAllTasks]: async (payload: unknown) => {
        // Now they should stay paused.
        waiting.clear()
        save()
        return run(Commands.PauseAllTasks, payload)
      },
    },
  }
}

/** The phone needs a moment to notice that its network is gone. Longer than PAUSE. */
const NOTICE_DELAY = 15_000

/**
 * Sends every notification to the Android app, also those that are hidden in
 * the page, and tells it which ones the user wants to see on the phone.
 */
export function forwardAndroidNotifications(
  eventBus: EventBus,
  settingsManager: SettingsManager,
  waiting: ReturnType<typeof createAndroidWaiting>
) {
  eventBus.on(Events.NotificationAdded, (payload) => {
    const notification = payload as AppNotification
    const { notifyOnComplete, notifyOnError } = settingsManager.getApp()
    const { kind, taskId } = notification
    const send = (show: boolean) =>
      eventBus.emit(Events.AndroidNotification, { ...notification, show })
    if (kind === NotificationKinds.TaskComplete) send(notifyOnComplete)
    else if (kind === NotificationKinds.TaskError && waiting.has(taskId ?? ''))
      setTimeout(
        () => send(notifyOnError && !waiting.goesOn(taskId ?? '')),
        NOTICE_DELAY
      )
    else send(notifyOnError)
  })
}

const WORKING = new Set([
  TaskStatus.Queued,
  TaskStatus.FetchingMetadata,
  TaskStatus.Downloading,
  TaskStatus.Finalizing,
  TaskStatus.Seeding,
])
const INSTALL_ENDED = new Set(['idle', 'installed', 'failed', 'cancelled'])

/**
 * Adds to the statistics what the phone has to stay awake for. That is more
 * than the active downloads of the engine: joining a video with its sound,
 * moving files, plugin jobs and installing a tool take time too.
 */
export function createAndroidStats(
  eventBus: EventBus,
  deps: {
    getTasks: () => DownloadTask[]
    getOperations: () => number
    getStats: () => GlobalStats
    getWaiting: () => Pick<AndroidStats, 'offlineTasks' | 'waitsFor'>
  }
) {
  const installing = new Set<string>()
  for (const event of [
    Events.YtdlpInstallStatusChanged,
    Events.FfmpegInstallStatusChanged,
  ]) {
    eventBus.on(event, (status) => {
      const { phase } = status as { phase: string }
      if (INSTALL_ENDED.has(phase)) installing.delete(event)
      else installing.add(event)
    })
  }
  const work = (): AndroidStats => {
    const tasks = deps.getTasks()
    const working = tasks.filter(
      (task) =>
        WORKING.has(task.status) ||
        task.storageOperation ||
        task.transitionPhase !== TransitionPhase.Idle
    )
    return {
      busyTasks: working.length + deps.getOperations() + installing.size,
      queuedTasks: tasks.filter((task) => task.status === TaskStatus.Queued)
        .length,
      ...deps.getWaiting(),
    }
  }
  const change = ({ busyTasks, offlineTasks, waitsFor }: AndroidStats) =>
    `${busyTasks} ${waitsFor} ${offlineTasks}`
  let last: { stats: object; change: string } | undefined
  const publish = (stats: object) => {
    const current = work()
    last = { stats, change: change(current) }
    eventBus.emit(Events.StatsUpdated, { ...stats, ...current })
  }
  // The engine rests ten seconds between statistics when it has nothing to do.
  // The phone should hear at once that a task began or that the last one ended.
  const refresh = () => {
    if (last && change(work()) !== last.change) publish(last.stats)
  }
  eventBus.on(Events.TaskUpdated, refresh)
  return {
    publish,
    refresh,
    queryHandlers: {
      [Queries.GetStats]: async () => ({ ...deps.getStats(), ...work() }),
    },
  }
}

/** Closes Motrix, not the phone, after all downloads finish. */
export function createAndroidCompletion(deps: {
  eventBus: EventBus
  getTasks: () => DownloadTask[]
  isEngineReady: () => boolean
  getStats: () => Promise<{ activeTasks: number; waitingTasks: number }>
  save: () => Promise<void>
  onError: (error: unknown) => void
}) {
  const { eventBus, getTasks } = deps
  let restored = false
  const isReady = () => restored && deps.isEngineReady()
  const controller = new CompletionShutdownController({
    supported: true,
    getTasks,
    isReady,
    probe: async () => {
      if (!isReady()) throw new Error('Motrix is not ready')
    },
    prepare: () => ({
      drain: async () => {},
      hasIncomingWork: () => false,
      release: () => {},
    }),
    save: async () => {
      // A new download may not have a task yet, so ask the engine too.
      const { activeTasks, waitingTasks } = await deps.getStats()
      const seeding = getTasks().filter(
        (task) => task.status === TaskStatus.Seeding
      ).length
      if (waitingTasks > 0 || activeTasks > seeding)
        throw new Error('Engine still has unfinished downloads')
      await deps.save()
    },
    // The app closes when its server ends without an error.
    requestShutdown: async () => {
      process.kill(process.pid, 'SIGTERM')
    },
    onState: (state) => eventBus.emit(Events.CompletionShutdownChanged, state),
    onError: deps.onError,
  })
  eventBus.on(Events.TaskUpdated, () => controller.evaluate())
  eventBus.on(Events.EngineStateChanged, () => controller.evaluate())
  eventBus.on(Events.EngineDisconnected, () => controller.interrupt())
  return {
    start() {
      restored = true
    },
    stop: () => controller.dispose(),
    commandHandlers: {
      [Commands.SetCompletionShutdown]: async (payload: unknown) =>
        controller.setEnabled(
          completionShutdownRequestSchema.parse(payload).enabled
        ),
    },
    queryHandlers: {
      [Queries.GetCompletionShutdown]: async () => controller.getState(),
    },
  }
}

export function createAndroidNat(deps: {
  eventBus: EventBus
  settingsManager: SettingsManager
  isEngineReady: () => boolean
}) {
  const stack = createNatManager({
    ...deps,
    networkMonitor: new NetworkMonitor({ snapshotFn: readRoute }),
  })
  const { manager } = stack
  const handlers = new NatCommandHandlers(manager, {
    dialogConfirm: async () => true,
  })
  return {
    async start() {
      stack.startDiagnostics()
      if (deps.settingsManager.get().nat.enabled) await manager.start()
    },
    async stop() {
      await stack.stopDiagnostics()
      await manager.stop()
    },
    commandHandlers: {
      [Commands.EnableNat]: async () => handlers.enable(),
      [Commands.DisableNat]: async () => handlers.disable(),
      [Commands.ForceRemapNat]: async () => handlers.forceRemap(),
      [Commands.RunNatDiagnostic]: async () => handlers.runDiagnostic(),
      [Commands.ExportNatBundle]: async () => handlers.exportBundle(),
    },
    queryHandlers: {
      [Queries.GetNatStatus]: async () => manager.getStatus(),
      [Queries.GetNatDiagnostic]: async () =>
        manager.getStatus().lastDiagnostic,
    },
  }
}

export function createAndroidYtdlp(deps: {
  eventBus: EventBus
  settingsManager: SettingsManager
  userDataDir: string
}) {
  const installation = createYtdlpInstallation(deps.userDataDir, (status) => {
    deps.eventBus.emit(Events.YtdlpInstallStatusChanged, status)
    if (status.phase === 'installed')
      deps.eventBus.emit(Events.MediaToolsChanged)
  })
  return {
    installation,
    stop: () => installation.installer.cancel(),
    commandHandlers: {
      [Commands.InstallYtdlp]: async (payload: unknown) => {
        z.undefined().parse(payload)
        return withMediaToolFetch(deps.settingsManager.getProxy(), (fetcher) =>
          installation.installer.install(fetcher)
        )
      },
      [Commands.CancelYtdlpInstall]: async (payload: unknown) => {
        z.undefined().parse(payload)
        installation.installer.cancel()
      },
    },
    queryHandlers: {
      [Queries.GetYtdlpInstallStatus]: async (payload: unknown) => {
        z.undefined().parse(payload)
        return installation.installer.status()
      },
    },
  }
}

const updatePayloadSchema = z.object({
  pluginId: z.string().regex(REGISTRY_PLUGIN_ID_RE),
})
const stagingPayloadSchema = z.object({ stagingId: z.string().min(1) })

export function builtinOverlayDir(userDataDir: string) {
  return path.join(userDataDir, 'builtin-updates')
}

export function createAndroidBuiltinUpdates(deps: {
  eventBus: EventBus
  fetchImpl: typeof fetch
  hostVersion: string
  pluginHost: PluginHost
  pluginRegistry: PluginRegistry
  registryClient: RegistryClient
  security: PluginSecurityService
  supersede: BuiltinUpdaterLifecycleSink['supersede']
  userDataDir: string
}) {
  const { eventBus, hostVersion, pluginHost, pluginRegistry } = deps
  const updater = new BuiltinUpdater({
    fetchImpl: deps.fetchImpl,
    security: deps.security,
    overlayDir: builtinOverlayDir(deps.userDataDir),
    hostVersion,
  })
  updater.bindLifecycleSink({
    applyPolicyMutation: (pluginId, publish) =>
      pluginHost.applyPolicyMutation(pluginId, publish),
    currentExecutable: (pluginId) => {
      const current = pluginRegistry.policySnapshot(pluginId)
      if (!current?.executableDigest) return undefined
      return {
        pluginId,
        version: current.version,
        digest: current.executableDigest,
      }
    },
    refreshRegistry: () => pluginRegistry.discover(),
    supersede: deps.supersede,
  })
  const finish = async (pluginId: string, wasActive: boolean) => {
    const restartRequired = wasActive
      ? await pluginHost.activate(pluginId).then(
          () => false,
          () => true
        )
      : false
    eventBus.emit(Events.PluginInstalled, { pluginId })
    return { ok: true, restartRequired }
  }
  const missing = () =>
    new AppError(
      ErrorCode.PluginManifestInvalid,
      'plugin.update.builtin_entry_missing'
    )
  return {
    start: () => updater.cleanupOrphans(),
    commandHandlers: {
      [Commands.InstallBuiltinUpdate]: async (payload: unknown) => {
        const { pluginId } = updatePayloadSchema.parse(payload)
        try {
          const entry = await deps.registryClient.get(pluginId, hostVersion)
          const failure = deps.registryClient.status().error
          if (!entry && failure) throw new PluginNetworkError(failure)
          const effective = pluginRegistry.get(pluginId)?.manifest
          if (entry?.origin !== 'builtin' || !effective) throw missing()
          const staged = await updater.stage(entry, effective)
          if (staged.trustChanged) return { needsConsent: true, ...staged }
          const wasActive = pluginHost.isActive(pluginId)
          await updater.commit(staged.stagingId)
          return await finish(pluginId, wasActive)
        } catch (error) {
          if (error instanceof PluginNetworkError)
            return { networkError: error.failure }
          throw error
        }
      },
      [Commands.ConfirmBuiltinUpdate]: async (payload: unknown) => {
        const { stagingId } = stagingPayloadSchema.parse(payload)
        const staged = updater.pluginIdForStaging(stagingId)
        if (!staged)
          throw new AppError(
            ErrorCode.PluginManifestInvalid,
            'plugin.update.builtin_staging_not_found'
          )
        const wasActive = pluginHost.isActive(staged)
        const { pluginId } = await updater.commit(stagingId)
        return finish(pluginId, wasActive)
      },
      [Commands.CancelBuiltinUpdate]: async (payload: unknown) => {
        await updater.cancel(stagingPayloadSchema.parse(payload).stagingId)
        return { ok: true }
      },
      [Commands.RevertBuiltinToBundled]: async (payload: unknown) => {
        const { pluginId } = updatePayloadSchema.parse(payload)
        const wasActive = pluginHost.isActive(pluginId)
        await updater.revert(pluginId)
        return finish(pluginId, wasActive)
      },
    },
  }
}
