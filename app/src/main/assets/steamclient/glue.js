// WinHub Steam client: page-side glue. Runs at document start in Steam's shared page.
// Builds window.SteamClient from the methods Steam registered, carries calls and callbacks over
// the browser link, and turns the windows Steam's page opens into Android views.
(function () {
  'use strict';
  if (window.__bl) return;
  var N = window.__blsteamNative;
  var BOOT = /*BOOT*/null;
  if (!N || !BOOT) return;
  var MAIN = BOOT.main;
  var te = new TextEncoder(), td = new TextDecoder();
  function post(o) { try { N.postMessage(JSON.stringify(o)); } catch (e) {} }
  var logged = {};
  function log(m) { post({ t: 'log', m: String(m) }); }
  function logOnce(m) { if (!logged[m]) { logged[m] = 1; log(m); } }

  // ---- protobuf ---------------------------------------------------------------------------
  function enc() {
    var a = [];
    var o = {
      a: a,
      v: function (n) {
        if (typeof n === 'bigint' || n < 0) {
          n = BigInt.asUintN(64, BigInt(typeof n === 'bigint' ? n : Math.trunc(n)));
          while (n >= 128n) { a.push(Number(n & 127n) | 128); n >>= 7n; }
          a.push(Number(n)); return o;
        }
        while (n >= 128) { a.push((n % 128) | 128); n = Math.floor(n / 128); }
        a.push(n); return o;
      },
      u: function (f, n) { o.v(f * 8); return o.v(n); },
      b: function (f, x) { return o.u(f, x ? 1 : 0); },
      by: function (f, u8) { o.v(f * 8 + 2); o.v(u8.length); for (var i = 0; i < u8.length; i++) a.push(u8[i]); return o; },
      s: function (f, str) { return o.by(f, te.encode(String(str))); },
      d: function (f, x) { o.v(f * 8 + 1); var dv = new DataView(new ArrayBuffer(8)); dv.setFloat64(0, x, true); for (var i = 0; i < 8; i++) a.push(dv.getUint8(i)); return o; },
      m: function (f, e) { return o.by(f, e.a); },
      out: function () { return Uint8Array.from(a); }
    };
    return o;
  }
  function dec(u8) {
    var r = [], p = 0, n = u8.length;
    function vi() { var lo = 0, hi = 0, s = 0, c; do { c = u8[p++]; if (s < 28) lo |= (c & 127) << s; else if (s === 28) { lo |= (c & 15) << 28; hi |= (c & 127) >> 4; } else hi |= (c & 127) << (s - 32); s += 7; } while (c & 128 && p < n); return { lo: lo | 0, n: (hi >>> 0) * 4294967296 + (lo >>> 0) }; }
    while (p < n) {
      var t = vi().n, f = Math.floor(t / 8), w = t & 7, x;
      if (w === 0) { x = vi(); r.push({ f: f, w: 0, n: x.n, lo: x.lo }); }
      else if (w === 1) { r.push({ f: f, w: 1, b: u8.subarray(p, p + 8) }); p += 8; }
      else if (w === 2) { x = vi().n; r.push({ f: f, w: 2, b: u8.subarray(p, p + x) }); p += x; }
      else if (w === 5) { r.push({ f: f, w: 5, b: u8.subarray(p, p + 4) }); p += 4; }
      else break;
    }
    return r;
  }
  function fld(fs, f) { for (var i = 0; i < fs.length; i++) if (fs[i].f === f) return fs[i]; return null; }
  function fstr(fs, f) { var x = fld(fs, f); return x && x.b ? td.decode(x.b) : ''; }
  function fnum(fs, f) { var x = fld(fs, f); return x ? x.n : 0; }
  function b64(u8) { var s = ''; for (var i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000)); return btoa(s); }
  function unb64(s) { var b = atob(s), u = new Uint8Array(b.length); for (var i = 0; i < b.length; i++) u[i] = b.charCodeAt(i); return u; }
  function send(cmd, handle, e) { post({ t: 'f', c: cmd, h: handle, d: b64(e ? e.out() : new Uint8Array(0)) }); }

  // ---- JS values --------------------------------------------------------------------------
  var fns = new Map(), fseq = 1;
  function fh(f) { var id = fseq++; fns.set(id, f); return id; }
  function encVal(v, depth) {
    var e = enc(); depth = depth || 0;
    if (v === undefined || v === null || depth > 24) return e;
    var t = typeof v;
    if (t === 'boolean') return e.b(1, v);
    if (t === 'number') {
      if (Number.isInteger(v)) { if (v >= -2147483648 && v <= 2147483647) return e.u(2, v); if (v >= 0 && v <= 4294967295) return e.u(3, v); }
      return e.d(4, v);
    }
    if (t === 'bigint') return e.d(4, Number(v));
    if (t === 'string') return e.s(5, v);
    if (t === 'function') return e.u(6, fh(v));
    if (v instanceof ArrayBuffer) return e.by(12, new Uint8Array(v));
    if (ArrayBuffer.isView(v)) return e.by(12, new Uint8Array(v.buffer, v.byteOffset, v.byteLength));
    if (Array.isArray(v)) { e.b(8, true); for (var i = 0; i < v.length; i++) e.m(9, encVal(v[i], depth + 1)); return e; }
    e.b(10, true);
    for (var k in v) { var x; try { x = v[k]; } catch (er) { continue; } if (x === undefined) continue; e.m(11, enc().s(1, k).m(2, encVal(x, depth + 1))); }
    return e;
  }
  function decVal(u8) {
    var fs = dec(u8), kind = 0, val, arr = [], obj = {};
    for (var i = 0; i < fs.length; i++) {
      var x = fs[i];
      switch (x.f) {
        case 1: val = x.n !== 0; kind = 1; break;
        case 2: val = x.lo; kind = 1; break;
        case 3: val = x.n; kind = 1; break;
        case 4: val = new DataView(x.b.buffer, x.b.byteOffset, 8).getFloat64(0, true); kind = 1; break;
        case 5: val = td.decode(x.b); kind = 1; break;
        case 6: val = x.n; kind = 1; break;
        case 12: val = x.b.slice().buffer; kind = 1; break;
        case 8: if (x.n) kind = 2; break;
        case 9: arr.push(decVal(x.b)); if (!kind) kind = 2; break;
        case 10: if (x.n) kind = 3; break;
        case 11: var pf = dec(x.b), pv = fld(pf, 2); obj[fstr(pf, 1)] = pv ? decVal(pv.b) : undefined; if (!kind) kind = 3; break;
      }
    }
    return kind === 1 ? val : kind === 2 ? arr : kind === 3 ? obj : undefined;
  }

  // ---- SteamClient ------------------------------------------------------------------------
  var clients = {};      // browser handle -> SteamClient object
  var wins = {};         // browser handle -> { win, x, y, w, h, name, visible }
  var open = {};         // promise calls Steam has not answered yet (for diagnosis)
  var recent = [];       // the last calls made, newest last
  function methodCall(owner, name, args) {
    recent.push(owner + ':' + name); if (recent.length > 200) recent.shift();
    var e = enc().u(1, owner).u(2, owner).s(3, name);
    for (var i = 0; i < args.length; i++) e.m(4, encVal(args[i]));
    send(110, owner, e);
  }
  // The Steam button (menu) and quick-menu button: Steam would report them from its own controller
  // reading; here the Android side does (__bl.sysKey: 0 = Steam menu, 1 = quick menu).
  var sysKeySubs = [];
  function sysKey(k) { sysKeySubs.slice().forEach(function (cb) { try { cb({ eKey: k, nControllerIndex: 0, nAppID: 0 }); } catch (e) { logOnce('system key listener: ' + e); } }); }
  // Play on one of the app's own games is handed to the app (it starts the game its normal way);
  // Steam is never asked to start those.
  var GAMES = BOOT.games || {};
  // Install: with more than one container the app first asks which container the game is for
  // (BOOT.containers). Steam's install window (state 7, "show config") waits for the answer, and its
  // install places are renamed with that container's drive letters; no answer cancels the install.
  var installApps = [], installHeld = null, installAnswered = false;
  function installWatch(cb) {
    return function (e) {
      try {
        var st = e ? e.eInstallState : -1;
        if (st === 0) { installAnswered = false; if (installHeld) installHeld = null; }
        else if (st === 7 && (BOOT.containers || 0) > 1 && !installAnswered) {
          if (installHeld) { installHeld.e = e; return; }
          var id = e.currentAppID || (e.rgAppIDs && e.rgAppIDs[0]) || installApps[0] || 0;
          log('install ' + id + ': asking which container');
          installHeld = { cb: cb, e: e };
          post({ t: 'installAsk', id: String(id) });
          return;
        }
      } catch (x) { log('install watch: ' + x); }
      cb(e);
    };
  }
  function installGo(names) {
    var h = installHeld; installHeld = null;
    if (!h) return;
    if (!names) { installAnswered = false; try { SC.Installs.CancelInstall(); } catch (x) { log('cancel install: ' + x); } return; }
    installAnswered = true;
    var done = function () { try { h.cb(h.e); } catch (x) { log('install window: ' + x); } };
    try {
      SC.InstallFolder.GetInstallFolders().then(function (list) {
        (list || []).forEach(function (f) {
          var n = names[String(f.strFolderPath || '').replace(/\/+$/, '')];
          if (n !== undefined && n !== f.strUserLabel) SC.InstallFolder.SetFolderLabel(f.nFolderIndex, n);
        });
        setTimeout(done, 300);
      }, done);
    } catch (x) { log('install places: ' + x); done(); }
  }
  function makeMethod(owner, name, type) {
    if (LOCAL[name]) return LOCAL[name];
    var f = makeMethod0(owner, name, type);
    if (name === 'Installs.RegisterForShowInstallWizard') return function (cb) { return f(typeof cb === 'function' ? installWatch(cb) : cb); };
    if (name === 'Installs.OpenInstallWizard') return function (ids) { installApps = Array.isArray(ids) ? ids.slice() : []; installAnswered = false; return f.apply(null, arguments); };
    if (name !== 'Apps.RunGame') return f;
    return function () {
      var id = String(arguments[0]);
      // Every game goes to the app: its own entries, and Steam games (a plain app id), which the
      // app starts from the files Steam installed.
      if (GAMES[id] || /^\d{1,9}$/.test(id)) { log('play ' + id); post({ t: 'play', id: id }); return type === 3 ? Promise.resolve() : undefined; }
      return f.apply(null, arguments);
    };
  }
  function makeMethod0(owner, name, type) {
    if (type === 3) return function () {
      var args = Array.prototype.slice.call(arguments);
      recent.push(owner + ':' + name); if (recent.length > 200) recent.shift();
      return new Promise(function (res, rej) {
        var r, j;
        r = fh(function (v) { fns.delete(r); fns.delete(j); delete open[r]; res(v); });
        j = fh(function (v) { fns.delete(r); fns.delete(j); delete open[r]; rej(v); });
        open[r] = owner + ':' + name;
        var e = enc().u(1, owner).u(2, owner).s(3, name);
        for (var i = 0; i < args.length; i++) e.m(4, encVal(args[i]));
        e.m(4, enc().b(10, true).m(11, enc().s(1, 'resolve').m(2, enc().u(6, r))).m(11, enc().s(1, 'reject').m(2, enc().u(6, j))));
        send(110, owner, e);
      });
    };
    if (type === 2) return function () {
      var args = Array.prototype.slice.call(arguments), ids = [], e = enc().u(1, owner).u(2, owner).s(3, name);
      recent.push(owner + ':' + name); if (recent.length > 200) recent.shift();
      if (name === 'System.UI.RegisterForSystemKeyEvents' && typeof args[0] === 'function') sysKeySubs.push(args[0]);
      for (var i = 0; i < args.length; i++) {
        if (typeof args[i] === 'function') { var id = fh(args[i]); ids.push(id); e.m(4, enc().u(6, id)); }
        else e.m(4, encVal(args[i]));
      }
      send(110, owner, e);
      return { unregister: function () { ids.forEach(function (id) { fns.delete(id); send(37, owner, enc().u(1, owner).u(2, owner).u(3, id)); }); ids = []; } };
    };
    return function () { methodCall(owner, name, Array.prototype.slice.call(arguments)); };
  }
  // ---- the device's own state ----------------------------------------------------------------
  // Steam reads network, battery, volume and brightness from Linux system services its small base
  // does not have. The Android side reports them (BOOT.sys, then __bl.sys) and these methods answer
  // Steam's page in Steam's place.
  var SYS = BOOT.sys || {};
  var sysSubs = { net: [], bat: [], vol: [], bri: [] };
  function sub(list, cb, first) {
    list.push(cb);
    setTimeout(function () { try { first(cb); } catch (e) { logOnce('device state: ' + e); } }, 0);
    return { unregister: function () { var i = list.indexOf(cb); if (i >= 0) list.splice(i, 1); } };
  }
  function netBytes() {
    var top = enc();
    if (SYS.net) {
      var wifi = SYS.net === 2;
      var d = enc().u(1, 1).u(2, wifi ? 2 : 1).u(3, 5).m(7, enc().b(4, true).b(5, true).b(6, true));
      if (wifi) d.m(10, enc().m(1, enc().u(1, 1).u(2, SYS.strength || 3).s(3, 'Wi-Fi').b(4, true).b(5, true).u(6, 0).b(12, true)));
      else d.m(9, enc().b(1, true).s(3, 'Network'));
      top.m(1, d);
    }
    top.b(2, SYS.net === 2);
    return top.out().buffer;
  }
  function batState() {
    return { bHasBattery: SYS.battery !== undefined, eACState: SYS.plugged ? 2 : 1, eBatteryState: SYS.full ? 3 : SYS.plugged ? 2 : 1,
      flLevel: SYS.battery !== undefined ? SYS.battery : 1, nSecondsRemaining: -1, bShutdownRequested: false, bNotificationToastEnabled: false };
  }
  function audioDevices() {
    return { activeOutputDeviceId: 1, activeInputDeviceId: -1, overrideOutputDeviceId: -1, overrideInputDeviceId: -1,
      vecDevices: [{ id: 1, sName: 'Speaker', bHasOutput: true, bHasInput: false, flOutputVolume: SYS.volume || 0, flInputVolume: 0,
        currentConfig: {}, availableConfigs: [], eConnectorType: 2, eBus: 0, bIsController: false,
        bSupportsHdmiCec: false, bHdmiCecEnabled: false, bHdmiCecActive: false }] };
  }
  var LOCAL = {
    'System.Network.RegisterForDeviceChanges': function (cb) { return sub(sysSubs.net, cb, function (f) { f(netBytes()); }); },
    'System.RegisterForBatteryStateChanges': function (cb) { return sub(sysSubs.bat, cb, function (f) { f(batState()); }); },
    'System.Audio.GetDevices': function () { return Promise.resolve(audioDevices()); },
    'System.Audio.RegisterForDeviceVolumeChanged': function (cb) { return sub(sysSubs.vol, cb, function () {}); },
    'System.Audio.SetDeviceVolume': function (id, type, v) { if (type === 1) { SYS.volume = v; post({ t: 'vol', v: v }); } return Promise.resolve(); },
    'System.Display.RegisterForBrightnessChanges': function (cb) { return sub(sysSubs.bri, cb, function (f) { f({ flBrightness: SYS.brightness !== undefined ? SYS.brightness : 0.5 }); }); },
    'System.Display.SetBrightness': function (v) { SYS.brightness = v; post({ t: 'bri', v: v }); }
  };
  function each(list, f) { list.slice().forEach(function (cb) { try { f(cb); } catch (e) { logOnce('device state: ' + e); } }); }
  function sysUpdate(o) {
    var was = SYS; SYS = o || {};
    if (SYS.brightness === undefined) SYS.brightness = was.brightness;
    if (was.net !== SYS.net || was.strength !== SYS.strength) each(sysSubs.net, function (cb) { cb(netBytes()); });
    if (was.battery !== SYS.battery || was.plugged !== SYS.plugged || was.full !== SYS.full) each(sysSubs.bat, function (cb) { cb(batState()); });
    if (was.volume !== SYS.volume) each(sysSubs.vol, function (cb) { cb(1, 1, SYS.volume || 0); });
  }
  var types = {};        // "Ns.Method" -> type, as registered for the shared page
  var known = {};        // "handle:Ns.Method" -> 1 once Steam registered it for that browser
  var waiting = {};      // "handle:Ns.Method" -> calls made before that registration arrived
  // A window Steam's page just opened is used at once, but Steam registers that window's own
  // methods a moment later. Calls made in between are held and sent when the registration arrives.
  function deferred(h, name) {
    var type = types[name], key = h + ':' + name;
    function real(args) { var c = clients[h], parts = name.split('.'), o = c; for (var i = 0; i < parts.length - 1; i++) o = o[parts[i]]; return o[parts[parts.length - 1]].apply(null, args); }
    return function () {
      var args = Array.prototype.slice.call(arguments);
      if (known[key]) return real(args);
      var q = waiting[key] || (waiting[key] = []);
      if (type === 3) return new Promise(function (res, rej) { q.push(function () { real(args).then(res, rej); }); });
      if (type === 2) { var sub = null, dead = false; q.push(function () { if (!dead) sub = real(args); }); return { unregister: function () { dead = true; if (sub) sub.unregister(); } }; }
      q.push(function () { real(args); });
    };
  }
  function register(handle, name, type) {
    var c = clients[handle]; if (!c) return;
    if (handle === MAIN) types[name] = type;
    var parts = name.split('.'), o = c;
    for (var i = 0; i < parts.length - 1; i++) { if (!Object.prototype.hasOwnProperty.call(o, parts[i])) o[parts[i]] = space(parts.slice(0, i + 1).join('.'), null, handle); o = o[parts[i]]; }
    o[parts[parts.length - 1]] = makeMethod(handle, name, type);
    var key = handle + ':' + name; known[key] = 1;
    var q = waiting[key]; if (q) { delete waiting[key]; q.forEach(function (f) { try { f(); } catch (e) { log('held call ' + name + ': ' + e); } }); }
  }
  // A SteamClient namespace. Steam registers most methods; the browser process supplies a few more
  // (mostly "RegisterFor..." subscriptions such as controller input). Those not implemented here yet
  // get a do-nothing subscription so Steam's page can start; anything else unknown stays undefined.
  function space(label, o, h) {
    return new Proxy(o || {}, { get: function (t, p) {
      if (typeof p === 'string' && LOCAL[label + '.' + p]) return LOCAL[label + '.' + p];
      if (p in t || typeof p !== 'string') return t[p];
      if (h && h !== MAIN && types[label + '.' + p] !== undefined) return deferred(h, label + '.' + p);
      if (label === 'Input') { logOnce('no-op ' + label + '.' + p); return /^Register/.test(p) ? function () { return { unregister: function () {} }; } : function () {}; }
      if (p === 'then' || p === 'toJSON') return undefined;
      if (p !== 'then' && p !== 'toJSON') logOnce('missing ' + label + '.' + p);
      return undefined;
    } });
  }
  function lenient(label, o) {
    return new Proxy(o, { get: function (t, p) { if (p in t || typeof p !== 'string' || p === 'then') return t[p]; logOnce('stub ' + label + '.' + p); return function () {}; } });
  }
  function setWin(h, o) { var w = wins[h]; if (!w) return; for (var k in o) w[k] = o[k]; o.t = 'win'; o.h = h; post(o); }
  function resized(h) { var w = wins[h]; if (w) send(91, h, enc().u(1, h).d(2, w.x).d(3, w.y).d(4, w.w).d(5, w.h)); }
  // ---- embedded web views (store, community): real Android WebViews laid over the window ------
  var bvs = {}, bvSeq = 1;
  function bvCreate(o, h) {
    var id = bvSeq++, subs = {};
    var say = function (op, x) { x = x || {}; x.t = 'bv'; x.op = op; x.id = id; post(x); };
    var v = {
      __id: id,
      on: function (ev, cb) { (subs[ev] = subs[ev] || []).push(cb); },
      off: function (ev, cb) { var l = subs[ev] || [], i = l.indexOf(cb); if (i >= 0) l.splice(i, 1); },
      SetBounds: function (x, y, w, hh) { say('bounds', { x: x, y: y, w: w, hh: hh }); },
      SetVisible: function (b) { say('visible', { v: !!b }); },
      LoadURL: function (u) { say('load', { url: String(u) }); },
      Reload: function () { say('reload'); }, GoBack: function () { say('back'); }, GoForward: function () { say('forward'); },
      StopLoad: function () { say('stop'); },
      SetFocus: function (b) { say('focus', { v: !!b }); }
    };
    v.SetSteamURLCallback = function (cb) { bvs[id].steamUrl = cb; };
    bvs[id] = { subs: subs, hist: [], at: -1 };
    log('BrowserView #' + id + ' ' + (o.strName || '') + ' ' + (o.strInitialURL || ''));
    say('create', { parent: o.parentPopupBrowserID || h, ua: o.strUserAgentIdentifier || '', url: o.strInitialURL || '' });
    return lenient('BrowserViewObj', v);
  }
  function bvEvent(id, ev, args) {
    var b = bvs[id]; if (!b) return;
    if (ev === 'steam-url') { try { if (b.steamUrl) b.steamUrl(args[0]); else SC.URL.ExecuteSteamURL(args[0]); } catch (e) { log('steam url: ' + e); } return; }
    var fire = function (name, a) { (b.subs[name] || []).slice().forEach(function (cb) { try { cb.apply(null, a || []); } catch (e) { logOnce('view listener ' + name + ': ' + e); } }); };
    if (ev === 'finished-request') {
      // Steam's page steers the view by its history list; keep one from the pages that finished loading.
      var u = args[0], h = b.hist;
      if (b.at > 0 && h[b.at - 1].url === u) b.at--;
      else if (b.at + 1 < h.length && h[b.at + 1].url === u) b.at++;
      else if (b.at < 0 || h[b.at].url !== u) { h.length = b.at + 1; h.push({ url: u, title: args[1] || '' }); b.at = h.length - 1; }
      fire(ev, args);
      fire('history-changed', [{ index: b.at, entries: h.slice() }]);
      return;
    }
    (b.subs[ev] || []).slice().forEach(function (cb) { try { cb.apply(null, args || []); } catch (e) { logOnce('view listener ' + ev + ': ' + e); } });
  }

  // Controller buttons come from the Android side (__bl.pad) and go to every listener Steam's page set up.
  var padSubs = [];
  function padSub(cb) { padSubs.push(cb); return { unregister: function () { var i = padSubs.indexOf(cb); if (i >= 0) padSubs.splice(i, 1); } }; }
  function pad(index, button, pressed) {
    padSubs.slice().forEach(function (cb) { try { cb(index, button, !!pressed, 0, 0); } catch (e) { logOnce('pad listener: ' + e); } });
  }
  function localParts(h) {
    var W = {
      ShowWindow: function () { setWin(h, { visible: true }); send(137, h, enc().u(1, h)); },
      HideWindow: function () { setWin(h, { visible: false }); send(105, h, enc().u(1, h)); },
      BringToFront: function () { setWin(h, { visible: true, front: true }); send(87, h, enc().u(1, h)); },
      Close: function () { var w = wins[h]; if (w && w.win && w.win !== window) try { w.win.close(); } catch (e) {} post({ t: 'close', h: h }); send(93, h, enc().u(1, h)); },
      ResizeTo: function (w, hh) { setWin(h, { w: w, hh: hh, h2: 1 }); },
      MoveTo: function (x, y) { setWin(h, { x: x, y: y }); },
      SetMinSize: function () {}, SetWindowIcon: function () {}, SetHideOnClose: function () {}, SetKeyFocus: function () {},
      SetResizeGrip: function () {}, SetModal: function () {}, MarkLastFocused: function () {}, SetComposition: function () {},
      GetWindowDimensions: function () { var w = wins[h] || {}; return Promise.resolve({ x: w.x || 0, y: w.y || 0, width: w.w || BOOT.W, height: w.h || BOOT.H }); },
      GetWindowRestoreDetails: function (cb) { if (typeof cb === 'function') cb(''); return Promise.resolve(''); },
      GetDefaultMonitorDimensions: function () { return Promise.resolve({ nFullWidth: BOOT.W, nFullHeight: BOOT.H, nUsableWidth: BOOT.W, nUsableHeight: BOOT.H, nFullLeft: 0, nFullTop: 0, nUsableLeft: 0, nUsableTop: 0 }); },
      IsWindowMinimized: function (cb) { if (typeof cb === 'function') cb(false); return Promise.resolve(false); },
      IsWindowMaximized: function (cb) { if (typeof cb === 'function') cb(false); return Promise.resolve(false); },
      DefaultMonitorHasFullscreenWindow: function () { return Promise.resolve(false); }
    };
    var BV = {
      Create: function (o) { return bvCreate(o || {}, h); },
      CreatePopup: function (o) {
        log('BrowserView.CreatePopup ' + JSON.stringify(o || {}));
        var id = popupSeq++, pv = popupViews[id] = { h: 0, visible: false, name: (o && o.strName) || '' };
        var obj = { on: function () {}, off: function () {}, SetVisible: function (b) { pv.visible = !!b; if (pv.h) popupShow(pv); },
          SetBounds: function () {}, SetWindowStackingOrder: function () {}, SetFocus: function () {} };
        return { strCreateURL: 'about:blank?browserviewpopup=1&requestid=' + id, browserView: lenient('BrowserViewObj', obj) };
      },
      Destroy: function (v) { if (v && v.__id) { post({ t: 'bv', op: 'destroy', id: v.__id }); delete bvs[v.__id]; } }
    };
    return {
      Window: lenient('Window', W),
      Browser: space('Browser', { GetBrowserID: function () { return h; }, NotifyUserActivation: function () {}, SetBackgroundThrottlingDisabled: function () {}, HideCursorUntilMouseEvent: function () {} }, h),
      Input: space('Input', { RegisterForControllerInputMessages: padSub, RegisterForControllerAnalogInputMessages: function () { return { unregister: function () {} }; }, EnableControllerAnalogInputMessages: function () {} }, h),
      BrowserView: lenient('BrowserView', BV)
    };
  }
  function makeClient(h) {
    var c = localParts(h);
    if (h !== MAIN) c = new Proxy(c, { get: function (t, p) {
      if (p in t || typeof p !== 'string') return t[p];
      if (clients[MAIN] && Object.prototype.hasOwnProperty.call(clients[MAIN], p)) return (t[p] = space(p, null, h));
      return undefined;
    } });
    clients[h] = c; return c;
  }

  // ---- windows opened by Steam's page -------------------------------------------------------
  // A window made for a BrowserView popup (Steam's screensaver, for one) is shown and hidden through
  // that view's SetVisible, not ShowWindow: it stays hidden until then. Steam's screensaver is never
  // shown (a black full-screen window over everything; the device has its own screen timeout).
  var popupSeq = 1, popupViews = {};
  function popupShow(pv) {
    var on = pv.visible && !/^Screensaver/i.test(pv.name);
    setWin(pv.h, on ? { visible: true, front: true } : { visible: false });
  }
  var nextPopup = 1000;
  var realOpen = window.open.bind(window);
  window.open = function (url, name, features) {
    url = url || 'about:blank';
    if (!/^about:blank/.test(url)) { log('window.open (not handled yet): ' + url); return null; }
    var h = nextPopup++, f = {}, q = {};
    String(features || '').split(',').forEach(function (kv) { var p = kv.split('='); f[p[0].trim()] = parseInt(p[1], 10); });
    (url.split('?')[1] || '').split('&').forEach(function (kv) { var p = kv.split('='); q[p[0]] = decodeURIComponent(p[1] || ''); });
    post({ t: 'open', h: h });
    var w = realOpen(url, name, features);
    if (!w) { log('window.open blocked for ' + name); return w; }
    wins[h] = { win: w, name: name, x: f.left || 0, y: f.top || 0, w: f.width || BOOT.W, h: f.height || BOOT.H, visible: false };
    try { w.SteamClient = makeClient(h); w.__blHandle = h; } catch (e) { log('popup client: ' + e); }
    log('open #' + h + ' "' + name + '" ' + url + ' [' + features + ']');
    place(h);
    if (q.browserviewpopup) { var pv = popupViews[q.requestid]; if (pv) { pv.h = h; popupShow(pv); } else setWin(h, { visible: false }); }
    // browser_handle = the opener (must be a browser Steam knows); popup_index = the new window's handle.
    send(122, MAIN, enc().u(1, MAIN).s(2, url).u(3, wins[h].x).u(4, wins[h].y).u(5, wins[h].w).u(6, wins[h].h).u(7, h).b(8, true).s(9, name || '').u(12, parseInt(q.createflags || '0', 10) || 0));
    return w;
  };
  // Where a window goes on the device screen. First version: everything fills the screen.
  function place(h) { post({ t: 'win', h: h, fullscreen: true }); }
  var _setWin = setWin;
  setWin = function (h, o) {
    if ('hh' in o) { o.h = undefined; var w = wins[h]; if (w) { w.w = o.w; w.h = o.hh; } log('win #' + h + ' size ' + o.w + 'x' + o.hh); resized(h); return; }
    if ('x' in o) { var w2 = wins[h]; if (w2) { w2.x = o.x; w2.y = o.y; } log('win #' + h + ' move ' + o.x + ',' + o.y); resized(h); return; }
    log('win #' + h + ' ' + JSON.stringify(o));
    _setWin(h, o);
  };

  // ---- frames from Steam --------------------------------------------------------------------
  function rx(cmd, handle, data) {
    var fs;
    try {
      switch (cmd) {
        case 33:
          fs = dec(unb64(data));
          var id = fnum(fs, 3), fn = fns.get(id), args = [];
          for (var i = 0; i < fs.length; i++) if (fs[i].f === 4) args.push(decVal(fs[i].b));
          if (fn) fn.apply(null, args); else logOnce('callback for unknown function ' + id);
          break;
        case 35: fs = dec(unb64(data)); log('exception from Steam: ' + fstr(fs, 3)); break;
        case 36: fs = dec(unb64(data)); register(fnum(fs, 1) || handle, fstr(fs, 2), fnum(fs, 3)); break;
        case 37: fs = dec(unb64(data)); fns.delete(fnum(fs, 3)); break;
        case 44: log('popup accepted #' + handle); send(90, handle, enc().u(1, handle)); (function (h) { var n = 0; var t = setInterval(function () { var w = wins[h]; if (!w || !w.win || ++n > 3) { clearInterval(t); return; } try { w.win.postMessage('popup-created', '*'); } catch (e) {} }, 150); })(handle); break;
        case 18: fs = dec(unb64(data)); var tw = (wins[handle] && wins[handle].win) || window; tw.eval(fstr(fs, 2)); break;
        case 6: if (wins[handle] && wins[handle].win !== window) { try { wins[handle].win.close(); } catch (e) {} post({ t: 'close', h: handle }); delete wins[handle]; delete clients[handle]; } break;
        default: logOnce('unhandled command ' + cmd + ' (handle ' + handle + ', ' + (data ? data.length : 0) + ' b64 chars)');
      }
    } catch (e) { log('rx ' + cmd + ': ' + (e && e.stack || e)); }
  }

  var SC = makeClient(MAIN);
  wins[MAIN] = { win: window, name: 'SharedJSContext', x: 0, y: 0, w: BOOT.W, h: BOOT.H, visible: false };
  (BOOT.methods || []).forEach(function (m) { if (!clients[m[0]]) makeClient(m[0]); register(m[0], m[1], m[2]); });
  window.SteamClient = SC;
  window.__bl = { pad: pad, sysKey: sysKey, sys: sysUpdate, installGo: installGo, bv: bvEvent, rx: rx, clients: clients, wins: wins, fns: fns, log: log, open: open, recent: recent, waiting: waiting, types: types };
  window.addEventListener('error', function (e) { log('page error: ' + e.message + ' @' + (e.filename || '').split('/').pop() + ':' + e.lineno); });
  window.addEventListener('unhandledrejection', function (e) { var r = e.reason; logOnce('unhandled rejection: ' + (r && (r.stack || r.message) || r)); });
  function nav() {
    var e = function () { return enc().u(1, MAIN).s(2, location.href); };
    send(144, MAIN, e().s(5, document.title).b(6, true));
    send(113, MAIN, e().s(3, document.title));
    send(99, MAIN, e().s(3, document.title));
  }
  window.addEventListener('load', nav);
  // one sign-in: hand the account the Steam store already uses to the client (once)
  var LOGIN = BOOT.login; delete BOOT.login;
  if (LOGIN && LOGIN.token && LOGIN.name) {
    var tried = false;
    try {
      SC.User.RegisterForLoginStateChange(function (acct, state) {
        if (tried || state !== 1) return;
        tried = true;
        log('sign-in: using the Steam store account');
        SC.Auth.SetLoginToken(LOGIN.token, LOGIN.name).then(function (r) {
          log('sign-in: result ' + (r && r.result) + (r && r.message ? ' (' + r.message + ')' : ''));
        }, function (e) { log('sign-in: failed ' + e); });
      });
    } catch (e) { log('sign-in: ' + e); }
  }
  post({ t: 'ready' });
  log('glue ready: ' + (BOOT.methods || []).length + ' methods, screen ' + BOOT.W + 'x' + BOOT.H);
})();
