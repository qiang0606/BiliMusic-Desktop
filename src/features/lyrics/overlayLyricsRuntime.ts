import {lyricDisplayText} from '../../domain/lyricDisplay'
import type {LyricLine} from '../../domain/lyrics'
import {configureOverlay, hideOverlay, observeOverlayLyrics, overlayLyricsStatus, syncPlaybackState, updateLyrics, updateTrackMeta, useOverlayLyrics, type OverlayLyricLineInput} from '../../services/overlayLyrics'
import {isAndroid} from '../../services/platform'
import {usePlayerStore, playbackClock} from '../player/playerStore'
import {getPlayerReadonlyState, subscribePlayerReadonly} from '../player/playerShell'

export type OverlayLyricsSyncInput = {
  trackId: string
  title: string
  artist: string
  coverUrl?: string
  lines: readonly LyricLine[]
  biasMs: number
  isPlaying: boolean
  rate: number
  positionSeconds: number
}

export function buildOverlayLyricLines(lines: readonly LyricLine[], biasMs: number): OverlayLyricLineInput[] {
  const result: OverlayLyricLineInput[] = []
  for (const line of lines) {
    const text = lyricDisplayText(line.text).trim()
    if (!text) continue
    const secondary = (line.translation || line.romanization || '').trim()
    result.push({
      timeMs: Math.max(0, Math.round(line.timeMs + biasMs)),
      text,
      ...(secondary ? {translation: secondary} : {})
    })
  }
  return result
}

const CALIBRATION_INTERVAL_MS = 1_500

export function createOverlayLyricsSync() {
  if (!isAndroid) {
    return {
      push: () => undefined,
      dispose: () => undefined
    }
  }

  let disposed = false
  let lastMetaSignature = ''
  let lastLyricsSignature = ''
  let lastPlaybackSignature = ''
  let lastInput: OverlayLyricsSyncInput | null = null

  const syncMetaIfChanged = (input: OverlayLyricsSyncInput, force = false) => {
    const signature = JSON.stringify([input.trackId, input.title, input.artist, input.coverUrl || ''])
    if (!force && signature === lastMetaSignature) return
    lastMetaSignature = signature
    void updateTrackMeta({
      title: input.title,
      artist: input.artist,
      coverUrl: input.coverUrl
    }).catch(() => {
      if (lastMetaSignature === signature) lastMetaSignature = ''
    })
  }

  const syncLyricsIfChanged = (input: OverlayLyricsSyncInput, force = false) => {
    const payload = buildOverlayLyricLines(input.lines, input.biasMs)
    const first = payload[0]
    const last = payload[payload.length - 1]
    const signature = JSON.stringify([input.trackId, input.biasMs, payload.length, first?.timeMs ?? -1, first?.text ?? '', first?.translation ?? '', last?.timeMs ?? -1, last?.text ?? ''])
    if (!force && signature === lastLyricsSignature) return
    lastLyricsSignature = signature
    void updateLyrics(payload).catch(() => {
      if (lastLyricsSignature === signature) lastLyricsSignature = ''
    })
  }

  const syncClock = (positionSeconds: number, isPlaying: boolean, rate: number, force = false) => {
    const currentTimeMs = Math.max(0, Math.round(positionSeconds * 1000))
    const signature = `${isPlaying ? 1 : 0}:${rate}:${Math.round(currentTimeMs / 250)}`
    if (!force && signature === lastPlaybackSignature) return
    lastPlaybackSignature = signature
    void syncPlaybackState({currentTimeMs, isPlaying, rate}).catch(() => {
      if (lastPlaybackSignature === signature) lastPlaybackSignature = ''
    })
  }

  const push = (input: OverlayLyricsSyncInput, force = false) => {
    if (disposed) return
    lastInput = input
    syncMetaIfChanged(input, force)
    syncLyricsIfChanged(input, force)
    if (force || useOverlayLyrics.getState().visible) {
      syncClock(input.positionSeconds, input.isPlaying, input.rate, force)
    }
  }

  const unobserveNative = observeOverlayLyrics(event => {
    if (disposed) return
    const player = usePlayerStore.getState()
    if (event.action === 'seek' && typeof event.positionMs === 'number' && Number.isFinite(event.positionMs)) {
      player.seek(Math.max(0, event.positionMs / 1000))
      syncClock(event.positionMs / 1000, player.status === 'playing', player.rate, true)
    } else if (event.action === 'previous') {
      void player.previous()
    } else if (event.action === 'next') {
      void player.next()
    } else if (event.action === 'toggle') {
      void player.toggle()
    } else if (event.action === 'state' && event.visible && !event.hidden && lastInput) {
      push({...lastInput, positionSeconds: playbackClock()}, true)
    }
  })

  const unsubscribePlayer = subscribePlayerReadonly((state, previous) => {
    if (disposed || !useOverlayLyrics.getState().visible) return
    const statusChanged = state.status !== previous.status
    const rateChanged = state.rate !== previous.rate
    const jumped = Math.abs(state.progressSeconds - previous.progressSeconds) > 1.2
    if (statusChanged || rateChanged || jumped) {
      syncClock(playbackClock(), state.status === 'playing', state.rate, true)
    }
  })

  const onOverlayChange = () => {
    if (disposed || !useOverlayLyrics.getState().visible || !lastInput) return
    const state = getPlayerReadonlyState()
    push(
      {
        ...lastInput,
        isPlaying: state.status === 'playing',
        rate: state.rate,
        positionSeconds: playbackClock()
      },
      true
    )
  }

  const onAccountChanging = () => {
    lastMetaSignature = ''
    lastLyricsSignature = ''
    lastPlaybackSignature = ''
    if (useOverlayLyrics.getState().visible) void hideOverlay().catch(() => undefined)
  }

  window.addEventListener('bilimusic-car-overlay-change', onOverlayChange)
  window.addEventListener('bilimusic-account-changing', onAccountChanging)

  const calibrationTimer = window.setInterval(() => {
    if (disposed || !useOverlayLyrics.getState().visible) return
    const state = getPlayerReadonlyState()
    if (!state.current) return
    syncClock(playbackClock(), state.status === 'playing', state.rate, true)
  }, CALIBRATION_INTERVAL_MS)

  const {fontScalePercent, backgroundOpacity} = useOverlayLyrics.getState()
  void configureOverlay({fontScalePercent, backgroundOpacity}).catch(() => undefined)
  void overlayLyricsStatus().catch(() => undefined)

  return {
    push,
    dispose: () => {
      if (disposed) return
      disposed = true
      window.clearInterval(calibrationTimer)
      window.removeEventListener('bilimusic-car-overlay-change', onOverlayChange)
      window.removeEventListener('bilimusic-account-changing', onAccountChanging)
      unsubscribePlayer()
      unobserveNative()
    }
  }
}
