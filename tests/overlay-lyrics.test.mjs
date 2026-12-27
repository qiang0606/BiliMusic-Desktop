import {test} from 'node:test'
import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'
import {build} from 'esbuild'

const root = 'native/android-player/'

test('overlay_lyrics command is wired across build.rs, default permissions, manifest, and Kotlin bridge', async () => {
  const [buildRs, defaultToml, gradleKts, pluginKt, manifestXml, bridgeKt, serviceKt, adapterKt] = await Promise.all([
    readFile(root + 'build.rs', 'utf8'),
    readFile(root + 'permissions/default.toml', 'utf8'),
    readFile(root + 'android/build.gradle.kts', 'utf8'),
    readFile(root + 'android/src/main/java/PlayerPlugin.kt', 'utf8'),
    readFile(root + 'android/src/main/AndroidManifest.xml', 'utf8'),
    readFile(root + 'android/src/main/java/LyricsOverlayBridge.kt', 'utf8'),
    readFile(root + 'android/src/main/java/LyricsOverlayService.kt', 'utf8'),
    readFile(root + 'android/src/main/java/LyricsOverlayAdapter.kt', 'utf8')
  ])

  assert.match(gradleKts, /minSdk\s*=\s*26/)
  assert.match(buildRs, /"overlay_lyrics"/)
  assert.match(defaultToml, /"allow-overlay-lyrics"/)
  assert.match(pluginKt, /@Command\s+fun\s+overlayLyrics\(/)
  assert.match(pluginKt, /@Command\s+fun\s+overlay_lyrics\(/)
  assert.match(pluginKt, /LyricsOverlayBridge\.listener\s*=/)
  assert.match(manifestXml, /android\.permission\.SYSTEM_ALERT_WINDOW/)
  assert.match(manifestXml, /android\.permission\.FOREGROUND_SERVICE_MEDIA_PLAYBACK/)
  assert.match(manifestXml, /android:name="app\.bilimusic\.player\.LyricsOverlayService"[\s\S]*?android:foregroundServiceType="mediaPlayback"/)
  assert.match(bridgeKt, /Settings\.canDrawOverlays/)
  assert.match(bridgeKt, /"configureOverlay"/)
  assert.match(bridgeKt, /"setOverlayHidden"/)
  // API 28 compatibility guards
  assert.match(serviceKt, /Build\.VERSION\.SDK_INT\s*>=\s*Build\.VERSION_CODES\.Q[\s\S]*?FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK/)
  assert.match(serviceKt, /Build\.VERSION\.SDK_INT\s*>=\s*Build\.VERSION_CODES\.R[\s\S]*?currentWindowMetrics/)
  // Adaptive landscape/portrait ratios, orientation persistence, resize handle, hide/show, and touch-through lock
  assert.match(serviceKt, /0\.22f/)
  assert.match(serviceKt, /0\.68f/)
  assert.match(serviceKt, /0\.72f/)
  assert.match(serviceKt, /0\.40f/)
  assert.match(serviceKt, /resizeFromBottomRight/)
  assert.match(serviceKt, /resizeOverlay/)
  assert.match(serviceKt, /EdgeFadeRecyclerView/)
  assert.match(serviceKt, /canHideOverlay/)
  assert.match(serviceKt, /createCollapsedBadge/)
  assert.match(serviceKt, /onTaskRemoved/)
  assert.match(serviceKt, /bringAppToForeground/)
  assert.match(serviceKt, /forceExitApp/)
  assert.match(serviceKt, /onConfigurationChanged/)
  assert.match(serviceKt, /FLAG_NOT_TOUCHABLE/)
  assert.match(serviceKt, /Gravity\.TOP or Gravity\.END/)
  assert.match(adapterKt, /RecyclerView\.Adapter/)
  assert.match(adapterKt, /computeAdaptiveOverlayFontScale/)
})

test('buildOverlayLyricLines applies bias, strips musical marks, and preserves translations', async () => {
  const bundled = await build({
    entryPoints: ['src/features/lyrics/overlayLyricsRuntime.ts'],
    bundle: true,
    write: false,
    format: 'esm',
    plugins: [
      {
        name: 'mock-overlay-runtime-deps',
        setup(pluginBuild) {
          pluginBuild.onResolve({filter: /overlayLyrics$/}, () => ({path: 'overlayLyrics', namespace: 'mock'}))
          pluginBuild.onResolve({filter: /platform$/}, () => ({path: 'platform', namespace: 'mock'}))
          pluginBuild.onResolve({filter: /playerStore$/}, () => ({path: 'playerStore', namespace: 'mock'}))
          pluginBuild.onResolve({filter: /playerShell$/}, () => ({path: 'playerShell', namespace: 'mock'}))
          pluginBuild.onLoad({filter: /.*/, namespace: 'mock'}, args => {
            if (args.path === 'platform') return {contents: 'export const isAndroid = false'}
            if (args.path === 'overlayLyrics') {
              return {
                contents: 'export const configureOverlay=async()=>({});export const hideOverlay=async()=>({});export const observeOverlayLyrics=()=>()=>{};export const overlayLyricsStatus=async()=>({});export const syncPlaybackState=async()=>{};export const updateLyrics=async()=>{};export const updateTrackMeta=async()=>{};export const useOverlayLyrics={getState:()=>({visible:false,fontScalePercent:100,backgroundOpacity:85})}'
              }
            }
            if (args.path === 'playerStore') return {contents: 'export const usePlayerStore={getState:()=>({})};export const playbackClock=()=>0'}
            return {contents: 'export const getPlayerReadonlyState=()=>({});export const subscribePlayerReadonly=()=>()=>{}'}
          })
        }
      }
    ]
  })
  const mod = await import(`data:text/javascript;base64,${Buffer.from(bundled.outputFiles[0].text).toString('base64')}`)
  const result = mod.buildOverlayLyricLines(
    [
      {timeMs: 1000, text: '♪ 起风了 ♪', translation: 'The wind rises'},
      {timeMs: 2000, text: '   '},
      {timeMs: 3500, text: '慢慢听', romanization: 'man man ting'}
    ],
    -500
  )
  assert.deepEqual(result, [
    {timeMs: 500, text: '起风了', translation: 'The wind rises'},
    {timeMs: 3000, text: '慢慢听', translation: 'man man ting'}
  ])
})

test('overlayLyrics bridge safely no-ops on non-Android platforms', async () => {
  const bundled = await build({
    entryPoints: ['src/services/overlayLyrics.ts'],
    bundle: true,
    write: false,
    format: 'esm',
    plugins: [
      {
        name: 'mock-non-android',
        setup(pluginBuild) {
          pluginBuild.onResolve({filter: /@tauri-apps\/api\/core$/}, () => ({path: 'tauri-core', namespace: 'mock'}))
          pluginBuild.onResolve({filter: /platform$/}, () => ({path: 'platform', namespace: 'mock'}))
          pluginBuild.onLoad({filter: /.*/, namespace: 'mock'}, args => {
            if (args.path === 'tauri-core') {
              return {contents: 'export const invoke=()=>{throw new Error("should not invoke")};export const addPluginListener=async()=>{throw new Error("should not listen")}'}
            }
            return {contents: 'export const isAndroid = false'}
          })
        }
      }
    ]
  })
  const mod = await import(`data:text/javascript;base64,${Buffer.from(bundled.outputFiles[0].text).toString('base64')}`)
  const status = await mod.showOverlay()
  assert.equal(status.supported, false)
  assert.equal(status.visible, false)
  const configured = await mod.configureOverlay({fontScalePercent: 120, backgroundOpacity: 70})
  assert.equal(configured.supported, false)
  assert.equal(configured.fontScalePercent, 120)
  assert.equal(configured.backgroundOpacity, 70)
  await mod.updateTrackMeta({title: 'test', artist: 'artist'})
  await mod.updateLyrics([{timeMs: 100, text: 'hello'}])
  await mod.syncPlaybackState({currentTimeMs: 100, isPlaying: true})
  const unsubscribe = mod.observeOverlayLyrics(() => undefined)
  unsubscribe()
})
