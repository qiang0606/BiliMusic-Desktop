import {useEffect} from 'react'
import {Columns2, Eye, EyeOff, LoaderCircle, LockKeyhole, LockKeyholeOpen} from '../../shared/icons'
import {
  configureOverlay,
  hideOverlay,
  OVERLAY_BG_OPACITY_MAX,
  OVERLAY_BG_OPACITY_MIN,
  OVERLAY_FONT_SCALE_MAX,
  OVERLAY_FONT_SCALE_MIN,
  overlayLyricsStatus,
  setOverlayHidden,
  setOverlayLocked,
  showOverlay,
  useOverlayLyrics
} from '../../services/overlayLyrics'
import {isAndroid} from '../../services/platform'

export function CarOverlayLyricsSettings() {
  const {visible, locked, hidden, busy, fontScalePercent, backgroundOpacity, error} = useOverlayLyrics()
  useEffect(() => {
    if (!isAndroid) return
    void overlayLyricsStatus().catch(() => undefined)
  }, [])
  if (!isAndroid) return null
  const toggleOverlay = async () => {
    try {
      if (visible) await hideOverlay()
      else await showOverlay(true)
    } catch {
      /* Error state is stored in useOverlayLyrics. */
    }
  }
  const toggleLock = async () => {
    try {
      await setOverlayLocked(!locked)
    } catch {
      /* Best-effort lock toggle. */
    }
  }
  const toggleHidden = async () => {
    if (locked) return
    try {
      await setOverlayHidden(!hidden)
    } catch {
      /* Best-effort hide/show toggle. */
    }
  }
  const updateFontScale = (value: number) => {
    void configureOverlay({fontScalePercent: value}).catch(() => undefined)
  }
  const updateBackgroundOpacity = (value: number) => {
    void configureOverlay({backgroundOpacity: value}).catch(() => undefined)
  }
  let statusDescription = '在导航等其他应用上方显示竖向多行滚动歌词，自动适配车机横屏与手机竖屏'
  if (visible) {
    if (locked) statusDescription = '已开启 · 已锁定触摸穿透（锁定时不可隐藏，可在通知栏或此处解锁）'
    else if (hidden) statusDescription = '已开启 · 当前已隐藏为边缘「词」悬浮标，点击悬浮标或下方可恢复显示'
    else statusDescription = '已开启 · 横竖屏自适应，支持顶部拖动、左右/底部缩放与一键隐藏'
  }
  return (
    <section className="settings-card car-overlay-lyrics-setting">
      <div className="settings-icon">
        <Columns2 />
      </div>
      <div>
        <strong id="car-overlay-lyrics-label">开启车机竖向悬浮歌词</strong>
        <small>{statusDescription}</small>
        <div style={{marginTop: '10px', display: 'flex', flexDirection: 'column', gap: '8px'}}>
          <label style={{display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px', fontSize: '13px'}}>
            <span>悬浮歌词字号 ({fontScalePercent}%)</span>
            <input
              aria-label="悬浮歌词字号"
              type="range"
              min={OVERLAY_FONT_SCALE_MIN}
              max={OVERLAY_FONT_SCALE_MAX}
              step={5}
              value={fontScalePercent}
              onChange={event => updateFontScale(Number(event.target.value))}
            />
          </label>
          <label style={{display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '12px', fontSize: '13px'}}>
            <span>背景透明度 ({backgroundOpacity}%)</span>
            <input
              aria-label="背景透明度"
              type="range"
              min={OVERLAY_BG_OPACITY_MIN}
              max={OVERLAY_BG_OPACITY_MAX}
              step={5}
              value={backgroundOpacity}
              onChange={event => updateBackgroundOpacity(Number(event.target.value))}
            />
          </label>
        </div>
        {visible && (
          <div style={{marginTop: '8px', display: 'flex', flexWrap: 'wrap', gap: '8px'}}>
            <button type="button" className="ui-btn ui-btn-ghost" aria-pressed={hidden} disabled={locked} onClick={() => void toggleHidden()}>
              {hidden ? <Eye size={15} /> : <EyeOff size={15} />}
              <span>{hidden ? '显示悬浮窗' : '隐藏悬浮窗'}</span>
            </button>
            <button type="button" className="ui-btn ui-btn-ghost" aria-pressed={locked} disabled={hidden} onClick={() => void toggleLock()}>
              {locked ? <LockKeyholeOpen size={15} /> : <LockKeyhole size={15} />}
              <span>{locked ? '解除触摸穿透锁定' : '锁定悬浮窗（触摸穿透）'}</span>
            </button>
          </div>
        )}
        {error && <small role="alert">{error}</small>}
      </div>
      <button className="auto-resume-switch" type="button" role="switch" aria-labelledby="car-overlay-lyrics-label" aria-checked={visible} disabled={busy} onClick={() => void toggleOverlay()}>
        {busy ? <LoaderCircle size={16} className="spin" /> : <span aria-hidden="true" />}
      </button>
    </section>
  )
}
