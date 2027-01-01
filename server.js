// Signaling + static file server + LAN discovery beacon.
// Standalone: `npm start`.  Embedded: require('./server').startServer() (used by the Electron app).
const http = require('http');
const fs = require('fs');
const path = require('path');
const os = require('os');
const dgram = require('dgram');
const { execFile, execFileSync, spawn } = require('child_process');
const { WebSocketServer } = require('ws');

const PUBLIC = path.join(__dirname, 'public');
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css' };
const DISCOVERY_PORT = 41234;           // the Fire TV app listens here for "CASTAPP|<port>"
const MAC = process.platform === 'darwin';

// This computer's volume/mute (Windows: pc-audio.ps1, macOS: AppleScript). Only the computer itself may call this,
// never other devices on the LAN.
function pcAudio(args, cb) {
  if (MAC) return macAudio(args, cb);
  execFile('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', path.join(__dirname, 'pc-audio.ps1'), ...args],
    { timeout: 15000, windowsHide: true }, (err, out) => {
      if (err) return cb(err);
      const [volume, muted] = out.trim().split(',').map(Number);
      cb(null, { volume, muted: !!muted });
    });
}

// macOS: the system output volume (0-100) and mute, through AppleScript. args are the Windows script's: -Volume N, -Mute 0|1.
function macAudio(args, cb) {
  const vol = args.indexOf('-Volume'), mute = args.indexOf('-Mute');
  const lines = [];
  if (vol >= 0) lines.push(`set volume output volume ${Number(args[vol + 1])}`);
  if (mute >= 0) lines.push(`set volume ${args[mute + 1] === '1' ? 'with' : 'without'} output muted`);
  lines.push('set s to get volume settings', 'return ((output volume of s) as text) & "," & ((output muted of s) as text)');
  execFile('osascript', lines.flatMap((l) => ['-e', l]), { timeout: 10000 }, (err, out) => {
    if (err) return cb(err);
    const [v, m] = out.trim().split(',');
    // "missing value": the output (e.g. an HDMI screen) has no volume of its own
    if (!Number.isFinite(Number(v)) || v === '') return cb(new Error('this sound output has no volume control'));
    cb(null, { volume: Number(v), muted: m === 'true' });
  });
}

function isLocal(req) {
  return ['127.0.0.1', '::1', '::ffff:127.0.0.1'].includes(req.socket.remoteAddress);
}

function handlePcAudio(req, res) {
  const origin = req.headers.origin;
  if (!isLocal(req) || (origin && new URL(origin).host !== req.headers.host)) { res.writeHead(403); return res.end(); }
  const reply = (err, data) => {
    res.writeHead(err ? 500 : 200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(err ? { error: String(err.message || err) } : data));
  };
  if (req.method === 'GET') return pcAudio([], reply);
  let body = '';
  req.on('data', (c) => { body += c; if (body.length > 1000) req.destroy(); });
  req.on('end', () => {
    let m; try { m = JSON.parse(body); } catch { return reply(new Error('bad json')); }
    const args = [];
    if (Number.isFinite(m.volume)) args.push('-Volume', String(Math.round(Math.max(0, Math.min(100, m.volume)))));
    if (typeof m.muted === 'boolean') args.push('-Mute', m.muted ? '1' : '0');
    pcAudio(args, reply);
  });
}

// ---- the mouse pointer while casting (Windows) ----
// The screen capture draws the pointer itself, even one a video player has hidden, so a still pointer would sit on the TV
// picture. While a cast runs, cursor-hide.ps1 hides it after 3 s without movement (see that file for how) and shows it on
// the next move. It stops, putting the user's pointers back, when its stdin closes: when the cast ends, or when Nav Cast
// exits or crashes.
let pointerHelper = null;
function setPointerHiding(on) {
  if (process.platform !== 'win32') return;
  if (on && !pointerHelper) {
    const h = spawn('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', path.join(__dirname, 'cursor-hide.ps1')],
      { windowsHide: true, stdio: ['pipe', 'ignore', 'ignore'] });
    h.on('error', () => {}); h.stdin.on('error', () => {});
    h.on('exit', () => { if (pointerHelper === h) pointerHelper = null; });
    pointerHelper = h;
  } else if (!on && pointerHelper) {
    try { pointerHelper.stdin.end(); } catch {}
    pointerHelper = null;
  }
}
// In case an earlier run was killed while the pointers were hidden (the helper puts them back itself in every other case)
function restorePointer() {
  if (process.platform !== 'win32') return;
  execFile('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', path.join(__dirname, 'cursor-hide.ps1'), '-Restore'],
    { timeout: 30000, windowsHide: true }, () => {});
}

function handlePcPointer(req, res) {
  const origin = req.headers.origin;
  if (!isLocal(req) || req.method !== 'POST' || (origin && new URL(origin).host !== req.headers.host)) { res.writeHead(403); return res.end(); }
  let body = '';
  req.on('data', (c) => { body += c; if (body.length > 200) req.destroy(); });
  req.on('end', () => {
    let m; try { m = JSON.parse(body); } catch { m = {}; }
    setPointerHiding(m.hide === true);
    res.writeHead(204); res.end();
  });
}

function lanAddresses() {
  const out = [];
  for (const list of Object.values(os.networkInterfaces()))
    for (const i of list) if (i.family === 'IPv4' && !i.internal) out.push(i);
  return out;
}

// ---- which address is "the Wi-Fi"? ----
// Virtual adapters (VMware, VirtualBox, Hyper-V/WSL, Docker, VPNs) get addresses too, but no other device can reach them.
// macOS: utun (VPN, iCloud Private Relay), awdl/llw (AirDrop), bridge/vmnet (VMs, Internet Sharing), anpi, ap (hotspot).
const VIRTUAL_NAME = /vmware|virtualbox|vbox|vethernet|hyper-v|wsl|docker|loopback|bluetooth|tailscale|zerotier|hamachi|vpn|npcap|tap-|tun\d|^utun|^awdl|^llw|^bridge|^vmnet|^anpi|^ap\d|^gif|^stf|^ppp/i;
const VIRTUAL_MAC = /^(00:50:56|00:0c:29|00:05:69|08:00:27|0a:00:27|00:15:5d)/i;

// The address this PC uses to reach its router/internet. A UDP "connect" only asks the OS which route it would use: nothing is sent.
function primaryAddress() {
  return new Promise((resolve) => {
    const s = dgram.createSocket('udp4');
    const done = (v) => { try { s.close(); } catch {} resolve(v); };
    s.on('error', () => done(null));
    try { s.connect(53, '8.8.8.8', () => { let a = null; try { a = s.address().address; } catch {} done(a); }); } catch { done(null); }
    setTimeout(() => done(null), 1500);
  });
}

// macOS names its adapters en0, en1, ...: ask which is the Wi-Fi ("Hardware Port: Wi-Fi / Device: en0"). Read once.
let macPorts;
function macPortName(dev) {
  if (macPorts === undefined) {
    macPorts = {};
    try {
      const out = execFileSync('networksetup', ['-listallhardwareports'], { timeout: 3000 }).toString();
      for (const m of out.matchAll(/Hardware Port: (.+)\r?\nDevice: (\S+)/g)) macPorts[m[2]] = m[1].trim();
    } catch {}
  }
  return macPorts[dev];
}

// Every address with a label, the recommended one first, virtual adapters last.
async function describeAddresses() {
  const primary = await primaryAddress();
  const out = [];
  for (const [dev, list] of Object.entries(os.networkInterfaces()))
    for (const i of list) {
      if (i.family !== 'IPv4' || i.internal) continue;
      const name = (MAC && macPortName(dev)) || dev;
      const virtual = VIRTUAL_NAME.test(dev) || VIRTUAL_MAC.test(i.mac || '');
      const kind = virtual ? 'Virtual adapter' : /wi-?fi|wlan|wireless/i.test(name) ? 'Wi-Fi' : /ethernet|^eth|^en\d|lan/i.test(name) ? 'Ethernet' : 'Network';
      out.push({ address: i.address, name, kind, virtual, recommended: false });
    }
  // Real adapters first: with a VPN on, the internet route goes through the VPN's virtual adapter, which other devices on
  // the Wi-Fi cannot reach. Among real adapters, the route's one wins, then Wi-Fi, then Ethernet.
  const rank = (d) => (d.virtual ? 100 : 0) + (d.address === primary ? 0 : 10) + ({ 'Wi-Fi': 0, Ethernet: 1 }[d.kind] ?? 2);
  out.sort((a, b) => rank(a) - rank(b));
  if (out.length && !out[0].virtual) out[0].recommended = true;      // the best real adapter
  return out;
}

function broadcastAddr(ip, mask) {
  const a = ip.split('.').map(Number), m = mask.split('.').map(Number);
  return a.map((x, k) => (x & m[k]) | (~m[k] & 255)).join('.');
}

// Name shown on the TV's device list. Override with the CAST_NAME environment variable.
// macOS: the name from Sharing settings ("Aditya's MacBook Air"), not the host name ("Adityas-MacBook-Air.local").
let macName;
function deviceName() {
  if (MAC && macName === undefined) {
    try { macName = execFileSync('scutil', ['--get', 'ComputerName'], { timeout: 2000 }).toString().trim(); } catch { macName = ''; }
  }
  return String(process.env.CAST_NAME || macName || os.hostname() || 'PC').replace(/[|\r\n]/g, ' ').slice(0, 40);
}

function startBeacon(getPort) {
  const sock = dgram.createSocket('udp4');
  sock.on('error', () => {});
  sock.bind(0, () => {
    sock.setBroadcast(true);
    const tick = () => {
      const msg = Buffer.from(`CASTAPP|${getPort()}|${deviceName()}`);
      for (const i of lanAddresses()) sock.send(msg, DISCOVERY_PORT, broadcastAddr(i.address, i.netmask), () => {});
    };
    tick();
    sock.timer = setInterval(tick, 2000);
  });
  return sock;
}

// Other Nav Cast computers on the network, from their beacons: a code typed in the Cast tab can be one shown by another
// computer's Receive tab (Mac -> PC, PC -> Mac). One entry per computer ("name|port" -> { address, port, name, seen }):
// a computer beacons from each of its adapters, so it can arrive from several addresses.
function listenForPeers(getPort, peers) {
  const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });
  sock.on('error', () => {});
  sock.on('message', (buf, from) => {
    const [tag, port, ...name] = buf.toString().split('|');
    if (tag !== 'CASTAPP' || !(Number(port) > 0)) return;
    if (Number(port) === getPort() && lanAddresses().some((i) => i.address === from.address)) return;   // our own beacon
    peers.set(`${name.join(' ')}|${port}`, { address: from.address, port: Number(port), name: name.join(' '), seen: Date.now() });
  });
  sock.bind(DISCOVERY_PORT);
  return sock;
}
const livePeers = (peers) => [...peers.values()].filter((p) => Date.now() - p.seen < 7000);

function createHttp(peers) {
  return http.createServer((req, res) => {
    const url = req.url.split('?')[0];
    if (url === '/api/pc-audio') return handlePcAudio(req, res);
    if (url === '/api/pc-pointer') return handlePcPointer(req, res);
    if (url === '/api/peers') {
      if (!isLocal(req)) { res.writeHead(403); return res.end(); }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify(livePeers(peers)));
    }
    if (url === '/api/info') {
      const port = res.socket.localPort;
      return describeAddresses().then((details) => {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ name: deviceName(), port, addresses: details.map((d) => d.address), details }));
      });
    }
    let p = url === '/' ? '/sender.html' : url;
    const file = path.join(PUBLIC, path.normalize(p).replace(/^(\.\.[/\\])+/, ''));
    if (!file.startsWith(PUBLIC)) { res.writeHead(403); return res.end(); }
    fs.readFile(file, (err, data) => {
      if (err) { res.writeHead(404); return res.end('Not found'); }
      res.writeHead(200, { 'Content-Type': TYPES[path.extname(file)] || 'application/octet-stream' });
      res.end(data);
    });
  });
}

function attachSignaling(server) {
  const rooms = new Map();    // code -> { receiver, sender }
  const wss = new WebSocketServer({ server });
  wss.on('error', () => {});   // it re-emits the HTTP server's errors (e.g. port in use); startServer handles those
  const send = (ws, msg) => ws && ws.readyState === 1 && ws.send(JSON.stringify(msg));
  const newCode = () => {
    let c;
    do { c = String(Math.floor(100000 + Math.random() * 900000)); } while (rooms.has(c));
    return c;
  };
  const RELAY = ['offer', 'answer', 'candidate', 'bye', 'audio-output', 'audio-state', 'stats-visible'];

  // Drop connections that vanished without closing (Wi-Fi off, a phone asleep): otherwise a dead sender would keep the
  // receiver busy. Browsers, the phone app and the TV app all answer pings by themselves.
  const beat = setInterval(() => {
    for (const c of wss.clients) {
      if (c.alive === false) { c.terminate(); continue; }
      c.alive = false;
      try { c.ping(); } catch {}
    }
  }, 15000);
  server.on('close', () => clearInterval(beat));

  wss.on('connection', (ws) => {
    ws.alive = true;
    ws.on('pong', () => { ws.alive = true; });
    ws.on('message', (raw) => {
      let m; try { m = JSON.parse(raw); } catch { return; }
      if (m.type === 'register') {               // receiver (TV)
        const code = newCode();
        const tvName = String(m.name || 'Fire TV').slice(0, 40);
        // decoder: the biggest picture the receiver can decode ({w, h}); the sender keeps its stream within it
        const d = m.decoder, decoder = d && d.w > 0 && d.h > 0 ? { w: Math.round(d.w), h: Math.round(d.h) } : undefined;
        rooms.set(code, { receiver: ws, sender: null, name: tvName, decoder });
        ws.code = code; ws.role = 'receiver';
        send(ws, { type: 'registered', code, pcName: deviceName() });
      } else if (m.type === 'join') {            // sender (PC)
        const room = rooms.get(String(m.code));
        if (!room) return send(ws, { type: 'error', message: 'Invalid code' });
        // a running cast is never taken over: the other device must stop it first (either end can)
        if (room.sender && room.sender !== ws && room.sender.readyState === 1)
          return send(ws, { type: 'error', busy: true, message: `${room.name} is already showing a cast. Stop that cast first, on either device.` });
        room.sender = ws; ws.code = String(m.code); ws.role = 'sender';
        send(ws, { type: 'joined', name: room.name, decoder: room.decoder });
        send(room.receiver, { type: 'sender-joined' });
      } else if (RELAY.includes(m.type)) {
        const room = rooms.get(ws.code);
        if (!room) return;
        send(ws.role === 'sender' ? room.receiver : room.sender, m);
        if (m.type === 'bye' && (ws.role === 'receiver' || room.sender === ws)) room.sender = null;   // stopped: free for the next device
      }
    });
    ws.on('close', () => {
      const room = rooms.get(ws.code);
      if (!room) return;
      if (ws.role === 'receiver') { send(room.sender, { type: 'bye' }); rooms.delete(ws.code); }
      else if (room.sender === ws) { room.sender = null; send(room.receiver, { type: 'bye' }); }   // not an earlier, already stopped sender
    });
  });
  return wss;
}

// Starts the server on the first free port at/after `port`. Resolves { port, close }.
function startServer(port = Number(process.env.PORT) || 3000) {
  return new Promise((resolve, reject) => {
    const tryListen = (p, left) => {
      const peers = new Map();
      const server = createHttp(peers);
      attachSignaling(server);
      server.once('error', (e) => {
        if (e.code === 'EADDRINUSE' && left > 0) tryListen(p + 1, left - 1); else reject(e);
      });
      server.listen(p, '0.0.0.0', () => {
        const beacon = startBeacon(() => p), listener = listenForPeers(() => p, peers);
        restorePointer();
        resolve({ port: p, close: () => { setPointerHiding(false); clearInterval(beacon.timer); try { beacon.close(); } catch {} try { listener.close(); } catch {} server.close(); } });
      });
    };
    tryListen(port, 9);
  });
}

module.exports = { startServer, lanAddresses };

if (require.main === module) {
  startServer().then(({ port }) => {
    console.log('\nScreencast server running.\n');
    console.log(`  On this PC, open (sender):  http://localhost:${port}/`);
    for (const i of lanAddresses()) console.log(`  On the Fire TV (receiver):  http://${i.address}:${port}/receiver.html`);
    console.log(`\n  This PC appears on the Fire TV app as "${deviceName()}" (UDP broadcast on port 41234).\n`);
  });
}
