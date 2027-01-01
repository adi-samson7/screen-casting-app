// Electron shell for the PC side: runs the signaling server and the sender UI in one app,
// and captures the screen (+ system audio) natively with GPU-accelerated video encoding.
const { app, BrowserWindow, desktopCapturer, session, screen, Menu, shell, powerSaveBlocker, systemPreferences, dialog } = require('electron');
const path = require('path');
const MAC = process.platform === 'darwin';

// ---- GPU / hardware acceleration ----
// Windows: let Chromium use the GPU even if it is on the driver blocklist, and keep captured frames on the GPU
// (zero-copy) so the hardware H.264 encoder (NVENC / Quick Sync / AMD VCE via Media Foundation) can read them directly.
// macOS keeps Chromium's defaults: the hardware encoder (VideoToolbox) is used as it is, and an old Mac's GPU stays
// on the blocklist if it is there for a reason.
if (!MAC) {
  app.commandLine.appendSwitch('ignore-gpu-blocklist');
  app.commandLine.appendSwitch('enable-gpu-rasterization');
  app.commandLine.appendSwitch('enable-zero-copy');
  app.commandLine.appendSwitch('enable-hardware-overlays', 'single-fullscreen,single-on-top,underlay');
  app.commandLine.appendSwitch('enable-features', [
    'MediaFoundationD3D11VideoCapture',
    'WebRtcUseGpuMemoryBufferVideoFrames',
    'PlatformHEVCEncoderSupport',
  ].join(','));
}
// The window is often minimized/behind other windows while casting; don't throttle it.
// (CalculateNativeWinOcclusion makes Chromium treat a covered window as hidden and slow its capture/encode.)
// WebRtcHideLocalIpsWithMdns: the Receive tab has no camera/screen permission, so Chromium would hide its address behind a
// "xxxx.local" name that Android cannot resolve. Switching that off lets a phone connect straight to this PC.
app.commandLine.appendSwitch('disable-features', 'CalculateNativeWinOcclusion,WebRtcHideLocalIpsWithMdns');
// WebRTC's rapid recovery: after a short network stall (an older Mac's Wi-Fi goes quiet for ~1 s every 2 minutes) it probes
// the previous rate and jumps back, instead of climbing slowly from the minimum. Measured casting to that Mac: back to the
// full 6 Mbit/s in 3 s instead of 23-25 s, and 10 s below 1080p in 5 minutes instead of 50.
app.commandLine.appendSwitch('force-fieldtrials', 'WebRTC-BweRapidRecoveryExperiment/Enabled/');
app.commandLine.appendSwitch('disable-renderer-backgrounding');
app.commandLine.appendSwitch('disable-background-timer-throttling');
app.commandLine.appendSwitch('disable-backgrounding-occluded-windows');

let win, serverHandle;

async function createWindow() {
  const { startServer } = require(path.join(__dirname, '..', 'server.js'));
  serverHandle = await startServer(3000);
  powerSaveBlocker.start('prevent-app-suspension');   // keep the PC awake and the app at full speed while it's open

  // Entire-screen capture without a picker, with system audio ("loopback") — no Chrome prompt needed.
  // macOS: no system audio (a Mac can't capture its own sound without extra software), and recording the screen needs the
  // user's OK in System Preferences; without it macOS delivers only the desktop background.
  session.defaultSession.setDisplayMediaRequestHandler(async (_request, callback) => {
    try {
      const primary = screen.getPrimaryDisplay();
      const sources = await desktopCapturer.getSources({ types: ['screen'], thumbnailSize: { width: 0, height: 0 } });
      if (MAC && systemPreferences.getMediaAccessStatus('screen') !== 'granted') {   // getSources above made macOS list the app
        callback({});
        askForScreenRecording();
        return;
      }
      const source = sources.find((s) => String(s.display_id) === String(primary.id)) || sources[0];
      callback(MAC ? { video: source } : { video: source, audio: 'loopback' });
    } catch (e) {
      console.error('capture failed', e);
      callback({});
    }
  }, { useSystemPicker: false });

  win = new BrowserWindow({
    width: 480, height: 820, minWidth: 420, minHeight: 700,
    title: 'Nav Cast', icon: path.join(__dirname, '..', 'assets', 'icon.ico'), backgroundColor: '#060A15', autoHideMenuBar: true,
    webPreferences: { backgroundThrottling: false, contextIsolation: true, nodeIntegration: false },
  });
  // macOS needs its menu bar for Cmd+C / Cmd+V / Cmd+Q; full screen is View > Enter Full Screen (Ctrl+Cmd+F)
  Menu.setApplicationMenu(MAC ? Menu.buildFromTemplate([
    { role: 'appMenu' }, { role: 'editMenu' }, { label: 'View', submenu: [{ role: 'togglefullscreen' }] }, { role: 'windowMenu' },
  ]) : null);
  // F11: full screen on / off (the page switches to its two-column layout when the window is wide)
  win.webContents.on('before-input-event', (e, input) => {
    if (input.type === 'keyDown' && input.key === 'F11') { win.setFullScreen(!win.isFullScreen()); e.preventDefault(); }
  });
  win.loadURL(`http://localhost:${serverHandle.port}/`);
  win.webContents.setWindowOpenHandler(({ url }) => { shell.openExternal(url); return { action: 'deny' }; });
}

// macOS: explain where to allow screen recording (it takes effect after Nav Cast is reopened)
async function askForScreenRecording() {
  const { response } = await dialog.showMessageBox(win, {
    type: 'info', buttons: ['Open System Preferences', 'Later'], defaultId: 0, cancelId: 1,
    message: 'Allow Nav Cast to record the screen',
    detail: 'In System Preferences > Security & Privacy > Privacy > Screen Recording, tick Nav Cast. Then quit Nav Cast (Cmd+Q) and open it again.',
  });
  if (response === 0) shell.openExternal('x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture');
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) app.quit();
else {
  app.on('second-instance', () => { if (win) { if (win.isMinimized()) win.restore(); win.focus(); } });
  app.whenReady().then(createWindow).catch((e) => { console.error(e); app.quit(); });
  app.on('window-all-closed', () => { if (serverHandle) serverHandle.close(); app.quit(); });
}
