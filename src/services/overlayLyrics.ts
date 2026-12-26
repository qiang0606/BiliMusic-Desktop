import {invoke} from '@tauri-apps/api/core'
import {create} from 'zustand'
import {isAndroid} from './platform'

export type OverlayTrackMeta = {
  title: string
  artist: string
  coverUrl?: string
}

export type OverlayLyricLineInput = {
  timeMs: number
  text: string
  translation?: string
}

export type OverlayPlaybackState = {
  currentTimeMs: number
  isPlaying: boolean
  rate?: number
}

export type OverlayAppearanceConfig = {
  fontScalePercent?: number
  backgroundOpacity?: number
}

export type OverlayLyricsStatus = {
  supported: boolean
  visible: boolean
  locked: boolean
  hidden?: boolean
  permissionRequired?: boolean
  fontScalePercent?: number
  backgroundOpacity?: number
  reason?: string
}

export type OverlayLyricsNativeEvent = {
  action: 'state' | 'seek' | 'previous' | 'toggle' | 'next'
  visible?: boolean
  locked?: boolean
  hidden?: boolean
  positionMs?: number
}

const FONT_SCALE_STORAGE_KEY = 'car-overlay-lyrics-font-scale'
const BG_OPACITY_STORAGE_KEY = 'car-overlay-lyrics-bg-opacity'

export const OVERLAY_FONT_SCALE_MIN = 70
export const OVERLAY_FONT_SCALE_MAX = 150
export const OVERLAY_FONT_SCALE_DEFAULT = 100
export const OVERLAY_BG_OPACITY_MIN = 20
export const OVERLAY_BG_OPACITY_MAX = 100
export const OVERLAY_BG_OPACITY_DEFAULT = 85

function clampNumber(value: number, min: number, max: number, fallback: number) {
  if (!Number.isFinite(value)) return fallback
  return Math.max(min, Math.min(max, Math.round(value)))
}

function readStoredInt(key: string, min: number, max: number, fallback: number) {
  try {
    if (typeof localStorage === 'undefined') return fallback
    const raw = localStorage.getItem(key)
    if (!raw) return fallback
    return clampNumber(Number(raw), min, max, fallback)
  } catch {
    return fallback
  }
}

function writeStoredInt(key: string, value: number) {
  try {
    if (typeof localStorage !== 'undefined') localStorage.setItem(key, String(value))
  } catch {
    /* Storage may be unavailable in restricted contexts. */
  }
}

const UNSUPPORTED_STATUS: OverlayLyricsStatus = {
  supported: false,
  visible: false,
  locked: false,
  hidden: false,
  reason: '仅支持在 Android 客户端中开启'
}

const overlayCommand = (data: object) => invoke<OverlayLyricsStatus>('plugin:android-player|overlay_lyrics', {data: JSON.stringify(data)})

export const useOverlayLyrics = create<{
  visible: boolean
  locked: boolean
  hidden: boolean
  busy: boolean
  permissionRequired: boolean
  fontScalePercent: number
  backgroundOpacity: number
  error: string
}>(() => ({
  visible: false,
  locked: false,
  hidden: false,
  busy: false,
  permissionRequired: false,
  fontScalePercent: readStoredInt(FONT_SCALE_STORAGE_KEY, OVERLAY_FONT_SCALE_MIN, OVERLAY_FONT_SCALE_MAX, OVERLAY_FONT_SCALE_DEFAULT),
  backgroundOpacity: readStoredInt(BG_OPACITY_STORAGE_KEY, OVERLAY_BG_OPACITY_MIN, OVERLAY_BG_OPACITY_MAX, OVERLAY_BG_OPACITY_DEFAULT),
  error: ''
}))

function applyStatus(status: OverlayLyricsStatus) {
  useOverlayLyrics.setState(previous => ({
    visible: Boolean(status.visible),
    locked: Boolean(status.locked),
    hidden: Boolean(status.visible) && Boolean(status.hidden),
    permissionRequired: Boolean(status.permissionRequired),
    fontScalePercent: status.fontScalePercent !== undefined ? clampNumber(status.fontScalePercent, OVERLAY_FONT_SCALE_MIN, OVERLAY_FONT_SCALE_MAX, previous.fontScalePercent) : previous.fontScalePercent,
    backgroundOpacity: status.backgroundOpacity !== undefined ? clampNumber(status.backgroundOpacity, OVERLAY_BG_OPACITY_MIN, OVERLAY_BG_OPACITY_MAX, previous.backgroundOpacity) : previous.backgroundOpacity
  }))
}

export function clearOverlayLyricsError() {
  useOverlayLyrics.setState({error: ''})
}

export async function overlayLyricsStatus(): Promise<OverlayLyricsStatus> {
  if (!isAndroid) return UNSUPPORTED_STATUS
  const status = await overlayCommand({action: 'status'})
  applyStatus(status)
  return status
}

function overlayErrorMessage(cause: unknown, fallback: string) {
  if (typeof cause === 'string' && cause.trim()) return cause
  if (cause instanceof Error && cause.message.trim()) return cause.message
  if (typeof cause === 'object' && cause !== null && 'message' in cause) {
    const message = (cause as {message?: unknown}).message
    if (typeof message === 'string' && message.trim()) return message
  }
  return fallback
}

export async function showOverlay(requestPermission = true): Promise<OverlayLyricsStatus> {
  if (!isAndroid) return UNSUPPORTED_STATUS
  if (useOverlayLyrics.getState().busy) return {...useOverlayLyrics.getState(), supported: true}
  useOverlayLyrics.setState({busy: true, error: ''})
  try {
    const status = await overlayCommand({action: 'showOverlay', requestPermission})
    applyStatus(status)
    if (!status.visible) {
      const message = status.reason || (status.permissionRequired ? '请允许悬浮窗权限后重新开启' : '无法开启车机竖向悬浮歌词')
      useOverlayLyrics.setState({error: message})
    } else {
      window.dispatchEvent(new Event('bilimusic-car-overlay-change'))
    }
    return status
  } catch (cause) {
    useOverlayLyrics.setState({error: overlayErrorMessage(cause, '无法开启车机竖向悬浮歌词，请重试')})
    throw cause
  } finally {
    useOverlayLyrics.setState({busy: false})
  }
}

export async function hideOverlay(): Promise<OverlayLyricsStatus> {
  if (!isAndroid) return UNSUPPORTED_STATUS
  if (useOverlayLyrics.getState().busy) return {...useOverlayLyrics.getState(), supported: true}
  useOverlayLyrics.setState({busy: true, error: ''})
  try {
    const status = await overlayCommand({action: 'hideOverlay'})
    applyStatus(status)
    window.dispatchEvent(new Event('bilimusic-car-overlay-change'))
    return status
  } catch (cause) {
    useOverlayLyrics.setState({error: overlayErrorMessage(cause, '无法关闭车机竖向悬浮歌词')})
    throw cause
  } finally {
    useOverlayLyrics.setState({busy: false})
  }
}

export async function setOverlayLocked(locked: boolean): Promise<OverlayLyricsStatus> {
  if (!isAndroid) return UNSUPPORTED_STATUS
  const status = await overlayCommand({action: 'setOverlayLocked', locked})
  applyStatus(status)
  return status
}

export async function setOverlayHidden(hidden: boolean): Promise<OverlayLyricsStatus> {
  if (!isAndroid) return UNSUPPORTED_STATUS
  if (hidden && useOverlayLyrics.getState().locked) {
    return {...useOverlayLyrics.getState(), supported: true, reason: '悬浮窗已锁定，请先解锁后再隐藏'}
  }
  const status = await overlayCommand({action: 'setOverlayHidden', hidden})
  applyStatus(status)
  if (!status.hidden && status.visible) {
    window.dispatchEvent(new Event('bilimusic-car-overlay-change'))
  }
  return status
}

export async function configureOverlay(config: OverlayAppearanceConfig): Promise<OverlayLyricsStatus> {
  const current = useOverlayLyrics.getState()
  const nextFont = config.fontScalePercent !== undefined ? clampNumber(config.fontScalePercent, OVERLAY_FONT_SCALE_MIN, OVERLAY_FONT_SCALE_MAX, current.fontScalePercent) : current.fontScalePercent
  const nextOpacity = config.backgroundOpacity !== undefined ? clampNumber(config.backgroundOpacity, OVERLAY_BG_OPACITY_MIN, OVERLAY_BG_OPACITY_MAX, current.backgroundOpacity) : current.backgroundOpacity
  if (config.fontScalePercent !== undefined) writeStoredInt(FONT_SCALE_STORAGE_KEY, nextFont)
  if (config.backgroundOpacity !== undefined) writeStoredInt(BG_OPACITY_STORAGE_KEY, nextOpacity)
  useOverlayLyrics.setState({fontScalePercent: nextFont, backgroundOpacity: nextOpacity})
  if (!isAndroid) return {...UNSUPPORTED_STATUS, fontScalePercent: nextFont, backgroundOpacity: nextOpacity}
  const status = await overlayCommand({
    action: 'configureOverlay',
    ...(config.fontScalePercent !== undefined ? {fontScalePercent: nextFont} : {}),
    ...(config.backgroundOpacity !== undefined ? {backgroundOpacity: nextOpacity} : {})
  })
  applyStatus(status)
  return status
}

export async function updateTrackMeta(meta: OverlayTrackMeta): Promise<void> {
  if (!isAndroid) return
  await overlayCommand({
    action: 'updateTrackMeta',
    title: meta.title || 'BiliMusic',
    artist: meta.artist || '',
    coverUrl: meta.coverUrl || ''
  })
}

export async function updateLyrics(lines: OverlayLyricLineInput[]): Promise<void> {
  if (!isAndroid) return
  await overlayCommand({
    action: 'updateLyrics',
    lines: lines.map(line => ({
      timeMs: Math.max(0, Math.round(line.timeMs)),
      text: line.text,
      ...(line.translation ? {translation: line.translation} : {})
    }))
  })
}

export async function syncPlaybackState(state: OverlayPlaybackState): Promise<void> {
  if (!isAndroid) return
  await overlayCommand({
    action: 'syncPlaybackState',
    currentTimeMs: Math.max(0, Math.round(state.currentTimeMs)),
    isPlaying: Boolean(state.isPlaying),
    ...(state.rate && Number.isFinite(state.rate) ? {rate: state.rate} : {})
  })
}

export function observeOverlayLyrics(onEvent: (event: OverlayLyricsNativeEvent) => void): () => void {
  if (!isAndroid) return () => undefined
  let active = true
  let unregister: (() => Promise<void>) | undefined
  void (async () => {
    try {
      const core = await import('@tauri-apps/api/core')
      const listener = await core.addPluginListener<OverlayLyricsNativeEvent>('android-player', 'overlayLyrics', payload => {
        if (!active || !payload) return
        if (payload.action === 'state') {
          useOverlayLyrics.setState({
            ...(payload.visible !== undefined ? {visible: Boolean(payload.visible)} : {}),
            ...(payload.locked !== undefined ? {locked: Boolean(payload.locked)} : {}),
            ...(payload.hidden !== undefined ? {hidden: Boolean(payload.hidden)} : {})
          })
        }
        onEvent(payload)
      })
      if (!active) {
        await listener.unregister()
      } else {
        unregister = () => listener.unregister()
      }
    } catch {
      /* Listener registration is best-effort outside Android native host. */
    }
  })()

  return () => {
    active = false
    if (unregister) void unregister().catch(() => undefined)
  }
}

export const overlayLyrics = {
  showOverlay,
  hideOverlay,
  setOverlayLocked,
  setOverlayHidden,
  configureOverlay,
  updateTrackMeta,
  updateLyrics,
  syncPlaybackState,
  status: overlayLyricsStatus,
  observe: observeOverlayLyrics
}
