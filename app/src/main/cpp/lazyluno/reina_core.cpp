// Reina Core v1.0.0 — sandboxed QuickJS browser-like JS runtime.
// No direct filesystem or network access; host HTTP stays in Kotlin OkHttp.

#include "lazyluno/reina_core.h"

#include <android/log.h>
#include <jni.h>
#include "../jni_str.h"

#include <nlohmann/json.hpp>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <random>
#include <sstream>
#include <string>
#include <time.h>
#include <unordered_map>
#include <vector>

extern "C" {
#include "quickjs/quickjs.h"
}

using nlohmann::json;

namespace reina {

namespace {

std::mutex gLogMu;
LogCallback gLogCb = nullptr;

double steadyNowMs() {
    using namespace std::chrono;
    return duration_cast<duration<double, std::milli>>(steady_clock::now().time_since_epoch()).count();
}

void emitLog(const char* level, const char* msg) {
    LogCallback cb = nullptr;
    {
        std::lock_guard<std::mutex> l(gLogMu);
        cb = gLogCb;
    }
    if (cb) {
        cb(level, msg);
    } else {
        int prio = ANDROID_LOG_INFO;
        if (level && level[0] == 'W') prio = ANDROID_LOG_WARN;
        else if (level && level[0] == 'E') prio = ANDROID_LOG_ERROR;
        __android_log_print(prio, "ReinaEngine", "%s", msg ? msg : "");
    }
}

std::string base64Encode(const uint8_t* data, size_t len) {
    static const char kTbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    out.reserve(((len + 2) / 3) * 4);
    for (size_t i = 0; i < len; i += 3) {
        uint32_t v = static_cast<uint32_t>(data[i]) << 16;
        if (i + 1 < len) v |= static_cast<uint32_t>(data[i + 1]) << 8;
        if (i + 2 < len) v |= static_cast<uint32_t>(data[i + 2]);
        out.push_back(kTbl[(v >> 18) & 63]);
        out.push_back(kTbl[(v >> 12) & 63]);
        out.push_back((i + 1 < len) ? kTbl[(v >> 6) & 63] : '=');
        out.push_back((i + 2 < len) ? kTbl[v & 63] : '=');
    }
    return out;
}

int b64Val(unsigned char c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+' || c == '-') return 62;
    if (c == '/' || c == '_') return 63;
    return -1;
}

std::string base64DecodeBinary(const std::string& in) {
    std::string out;
    out.reserve((in.size() * 3) / 4);
    int val = 0;
    int valb = -8;
    for (unsigned char c : in) {
        if (c == '=' || c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
        int d = b64Val(c);
        if (d < 0) continue;
        val = (val << 6) + d;
        valb += 6;
        if (valb >= 0) {
            out.push_back(static_cast<char>((val >> valb) & 0xFF));
            valb -= 8;
        }
    }
    return out;
}

// Compact browser DOM + Web API bootstrap running inside Reina Core v1.0.0.
static const char* kReinaBootstrapJs = R"JS(
(function (g) {
  'use strict';

  var _missSet = Object.create(null);
  function _recordMiss(name) {
    if (name && Object.keys(_missSet).length < 64) _missSet[String(name)] = true;
  }

  g.Reina = {
    core: 'Reina Core v1.0.0',
    engine: 'Reina Engine v1.0.0',
    version: '1.0.0',
    shimMisses: function () { return Object.keys(_missSet); },
    _miss: _recordMiss
  };

  function _toStr(v) {
    try { return typeof v === 'string' ? v : JSON.stringify(v); } catch (e) { return String(v); }
  }

  g.console = {
    log: function () { __reina_log('I', Array.prototype.slice.call(arguments).map(_toStr).join(' ')); },
    info: function () { __reina_log('I', Array.prototype.slice.call(arguments).map(_toStr).join(' ')); },
    debug: function () { __reina_log('I', Array.prototype.slice.call(arguments).map(_toStr).join(' ')); },
    warn: function () { __reina_log('W', Array.prototype.slice.call(arguments).map(_toStr).join(' ')); },
    error: function () { __reina_log('E', Array.prototype.slice.call(arguments).map(_toStr).join(' ')); }
  };

  // Base64 helpers backed by native C++
  g.btoa = function (s) {
    var str = String(s == null ? '' : s);
    var u = new Uint8Array(str.length);
    for (var i = 0; i < str.length; i++) u[i] = str.charCodeAt(i) & 0xff;
    return __reina_b64encode(u.buffer);
  };
  g.atob = function (s) {
    var ab = __reina_b64decode(String(s == null ? '' : s));
    var u = new Uint8Array(ab);
    var out = '';
    for (var i = 0; i < u.length; i++) out += String.fromCharCode(u[i]);
    return out;
  };

  // TextEncoder / TextDecoder (UTF-8)
  g.TextEncoder = function TextEncoder() { this.encoding = 'utf-8'; };
  g.TextEncoder.prototype.encode = function (s) {
    var str = String(s == null ? '' : s);
    var out = [];
    for (var i = 0; i < str.length; i++) {
      var c = str.charCodeAt(i);
      if (c < 0x80) out.push(c);
      else if (c < 0x800) out.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
      else if (c >= 0xd800 && c <= 0xdbff && i + 1 < str.length) {
        var c2 = str.charCodeAt(++i);
        var cp = 0x10000 + (((c & 0x3ff) << 10) | (c2 & 0x3ff));
        out.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
      } else {
        out.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
      }
    }
    return new Uint8Array(out);
  };
  g.TextDecoder = function TextDecoder() { this.encoding = 'utf-8'; };
  g.TextDecoder.prototype.decode = function (buf) {
    var u = buf instanceof Uint8Array ? buf : new Uint8Array(buf && buf.buffer ? buf.buffer : (buf || 0));
    var out = '';
    for (var i = 0; i < u.length;) {
      var b = u[i++];
      if (b < 0x80) out += String.fromCharCode(b);
      else if ((b & 0xe0) === 0xc0 && i < u.length) out += String.fromCharCode(((b & 0x1f) << 6) | (u[i++] & 0x3f));
      else if ((b & 0xf0) === 0xe0 && i + 1 < u.length) out += String.fromCharCode(((b & 0x0f) << 12) | ((u[i++] & 0x3f) << 6) | (u[i++] & 0x3f));
      else if ((b & 0xf8) === 0xf0 && i + 2 < u.length) {
        var cp = ((b & 0x07) << 18) | ((u[i++] & 0x3f) << 12) | ((u[i++] & 0x3f) << 6) | (u[i++] & 0x3f);
        cp -= 0x10000;
        out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
      }
    }
    return out;
  };

  // Timers + event-loop queue driven by Reina Core native pump
  var _nextTimerId = 1;
  var _timers = [];
  function _schedule(fn, delay, interval, args) {
    var id = _nextTimerId++;
    var ms = Math.max(0, Number(delay) || 0);
    _timers.push({ id: id, at: __reina_now() + ms, interval: interval ? Math.max(1, ms) : 0, fn: fn, args: args || [] });
    return id;
  }
  g.setTimeout = function (fn, delay) { return _schedule(fn, delay, false, Array.prototype.slice.call(arguments, 2)); };
  g.setInterval = function (fn, delay) { return _schedule(fn, delay, true, Array.prototype.slice.call(arguments, 2)); };
  g.clearTimeout = g.clearInterval = function (id) {
    for (var i = _timers.length - 1; i >= 0; i--) if (_timers[i].id === id) _timers.splice(i, 1);
  };
  g.queueMicrotask = function (fn) { Promise.resolve().then(fn); };
  g.requestAnimationFrame = function (fn) { return _schedule(function () { fn(__reina_now()); }, 16, false, []); };
  g.cancelAnimationFrame = g.clearTimeout;
  g.__reina_pending_timers = function () { return _timers.length; };
  g.__reina_tick = function () {
    if (!_timers.length) return 0;
    var now = __reina_now();
    var ran = 0;
    _timers.sort(function (a, b) { return a.at - b.at; });
    var due = [];
    for (var i = 0; i < _timers.length; i++) {
      if (_timers[i].at <= now) due.push(_timers[i]);
    }
    if (!due.length) {
      return Math.max(1, Math.min(50, Math.floor(_timers[0].at - now)));
    }
    for (var j = 0; j < due.length; j++) {
      var t = due[j];
      var idx = _timers.indexOf(t);
      if (idx === -1) continue;
      if (t.interval > 0) {
        t.at = now + t.interval;
      } else {
        _timers.splice(idx, 1);
      }
      try {
        if (typeof t.fn === 'function') t.fn.apply(g, t.args);
      } catch (e) {
        __reina_log('E', 'timer error: ' + (e && (e.stack || e.message) || e));
      }
      ran++;
    }
    return _timers.length ? 1 : 0;
  };

  // Performance
  var _originTime = Date.now();
  var _startPerf = __reina_now();
  g.performance = {
    timeOrigin: _originTime,
    now: function () { return Math.max(0, __reina_now() - _startPerf); },
    mark: function () {},
    measure: function () {},
    clearMarks: function () {},
    clearMeasures: function () {},
    getEntriesByType: function () { return []; },
    getEntriesByName: function () { return []; },
    timing: {
      navigationStart: _originTime,
      fetchStart: _originTime,
      domLoading: _originTime + 1,
      domInteractive: _originTime + 5,
      domContentLoadedEventEnd: _originTime + 6,
      loadEventEnd: _originTime + 10
    }
  };

  // Crypto backed by OS entropy in C++
  g.crypto = {
    getRandomValues: function (arr) {
      if (!arr || !arr.byteLength) return arr;
      var raw = new Uint8Array(__reina_random(arr.byteLength));
      new Uint8Array(arr.buffer, arr.byteOffset, arr.byteLength).set(raw);
      return arr;
    },
    randomUUID: function () {
      var b = new Uint8Array(16);
      g.crypto.getRandomValues(b);
      b[6] = (b[6] & 0x0f) | 0x40;
      b[8] = (b[8] & 0x3f) | 0x80;
      var h = [];
      for (var i = 0; i < 16; i++) h.push((b[i] + 0x100).toString(16).slice(1));
      return h.slice(0, 4).join('') + '-' + h.slice(4, 6).join('') + '-' + h.slice(6, 8).join('') + '-' +
        h.slice(8, 10).join('') + '-' + h.slice(10, 16).join('');
    },
    subtle: {
      digest: function () { _recordMiss('crypto.subtle.digest'); return Promise.reject(new Error('not supported')); }
    }
  };

  // EventTarget / Events
  function Event(type, init) {
    this.type = String(type || '');
    this.bubbles = !!(init && init.bubbles);
    this.cancelable = !!(init && init.cancelable);
    this.defaultPrevented = false;
    this.target = null;
    this.currentTarget = null;
    this.timeStamp = g.performance.now();
  }
  Event.prototype.preventDefault = function () { if (this.cancelable) this.defaultPrevented = true; };
  Event.prototype.stopPropagation = function () {};
  Event.prototype.stopImmediatePropagation = function () {};
  function CustomEvent(type, init) {
    Event.call(this, type, init);
    this.detail = init && init.detail !== undefined ? init.detail : null;
  }
  CustomEvent.prototype = Object.create(Event.prototype);
  g.Event = Event;
  g.CustomEvent = CustomEvent;

  function EventTarget() { this._listeners = Object.create(null); }
  EventTarget.prototype.addEventListener = function (t, fn) {
    if (!fn) return;
    var k = String(t);
    (this._listeners[k] || (this._listeners[k] = [])).push(fn);
  };
  EventTarget.prototype.removeEventListener = function (t, fn) {
    var a = this._listeners[String(t)];
    if (!a) return;
    var i = a.indexOf(fn);
    if (i >= 0) a.splice(i, 1);
  };
  EventTarget.prototype.dispatchEvent = function (ev) {
    if (!ev) return true;
    ev.target = ev.target || this;
    ev.currentTarget = this;
    var a = (this._listeners[ev.type] || []).slice();
    for (var i = 0; i < a.length; i++) {
      try {
        if (typeof a[i] === 'function') a[i].call(this, ev);
        else if (a[i] && typeof a[i].handleEvent === 'function') a[i].handleEvent(ev);
      } catch (e) {
        __reina_log('E', 'event error: ' + (e && e.message || e));
      }
    }
    return !ev.defaultPrevented;
  };
  g.EventTarget = EventTarget;

  // Storage
  function _makeStorage() {
    var m = Object.create(null);
    return {
      get length() { return Object.keys(m).length; },
      key: function (i) { return Object.keys(m)[i] || null; },
      getItem: function (k) { k = String(k); return Object.prototype.hasOwnProperty.call(m, k) ? m[k] : null; },
      setItem: function (k, v) { m[String(k)] = String(v); },
      removeItem: function (k) { delete m[String(k)]; },
      clear: function () { m = Object.create(null); }
    };
  }
  g.localStorage = _makeStorage();
  g.sessionStorage = _makeStorage();

  // Lightweight DOM
  function DOMTokenList(el) { this._el = el; this._set = []; }
  DOMTokenList.prototype.add = function () {
    for (var i = 0; i < arguments.length; i++) if (this._set.indexOf(arguments[i]) < 0) this._set.push(arguments[i]);
  };
  DOMTokenList.prototype.remove = function () {
    for (var i = 0; i < arguments.length; i++) {
      var idx = this._set.indexOf(arguments[i]);
      if (idx >= 0) this._set.splice(idx, 1);
    }
  };
  DOMTokenList.prototype.contains = function (c) { return this._set.indexOf(c) >= 0; };
  DOMTokenList.prototype.toString = function () { return this._set.join(' '); };

  function Node(nodeType, nodeName) {
    EventTarget.call(this);
    this.nodeType = nodeType;
    this.nodeName = nodeName;
    this.parentNode = null;
    this.childNodes = [];
    this.children = [];
    this._text = '';
  }
  Node.prototype = Object.create(EventTarget.prototype);
  Node.prototype.appendChild = function (child) {
    if (!child) return child;
    if (child.nodeType === 11) {
      while (child.childNodes.length) this.appendChild(child.childNodes[0]);
      return child;
    }
    if (child.parentNode) child.parentNode.removeChild(child);
    child.parentNode = this;
    this.childNodes.push(child);
    if (child.nodeType === 1) this.children.push(child);
    return child;
  };
  Node.prototype.insertBefore = function (child, ref) {
    if (!ref) return this.appendChild(child);
    if (child.parentNode) child.parentNode.removeChild(child);
    var i = this.childNodes.indexOf(ref);
    if (i < 0) return this.appendChild(child);
    child.parentNode = this;
    this.childNodes.splice(i, 0, child);
    if (child.nodeType === 1) this.children.push(child);
    return child;
  };
  Node.prototype.removeChild = function (child) {
    var i = this.childNodes.indexOf(child);
    if (i >= 0) this.childNodes.splice(i, 1);
    var j = this.children.indexOf(child);
    if (j >= 0) this.children.splice(j, 1);
    if (child) child.parentNode = null;
    return child;
  };
  Node.prototype.contains = function (other) {
    var cur = other;
    while (cur) { if (cur === this) return true; cur = cur.parentNode; }
    return false;
  };
  Object.defineProperty(Node.prototype, 'textContent', {
    get: function () {
      if (this.nodeType === 3 || this.nodeType === 8) return this._text;
      return this.childNodes.map(function (c) { return c.textContent; }).join('');
    },
    set: function (v) {
      if (this.nodeType === 3 || this.nodeType === 8) { this._text = String(v == null ? '' : v); return; }
      this.childNodes = []; this.children = [];
      if (v != null && String(v).length) this.appendChild(document.createTextNode(String(v)));
    }
  });
  Object.defineProperty(Node.prototype, 'firstChild', { get: function () { return this.childNodes[0] || null; } });
  Object.defineProperty(Node.prototype, 'lastChild', { get: function () { return this.childNodes[this.childNodes.length - 1] || null; } });

  function Element(tag) {
    var upper = String(tag || 'DIV').toUpperCase();
    Node.call(this, 1, upper);
    this.tagName = upper;
    this._attrs = Object.create(null);
    this.style = {
      setProperty: function (k, v) { this[k] = String(v); },
      getPropertyValue: function (k) { return this[k] || ''; },
      removeProperty: function (k) { delete this[k]; },
      cssText: ''
    };
    this.classList = new DOMTokenList(this);
    this.dataset = {};
    this.innerHTML = '';
    this.clientWidth = 0; this.clientHeight = 0;
    this.offsetWidth = 0; this.offsetHeight = 0;
    this.scrollWidth = 0; this.scrollHeight = 0;
    this.tabIndex = -1;
    if (upper === 'CANVAS') {
      this.width = 300;
      this.height = 150;
      this.getContext = function (type) {
        if (type === '2d') {
          return {
            fillStyle: '#000', strokeStyle: '#000', font: '14px sans-serif',
            fillRect: function () {}, clearRect: function () {}, strokeRect: function () {},
            fillText: function () {}, beginPath: function () {}, closePath: function () {},
            arc: function () {}, fill: function () {}, stroke: function () {},
            moveTo: function () {}, lineTo: function () {}, save: function () {}, restore: function () {},
            measureText: function (t) { return { width: String(t || '').length * 7 }; },
            getImageData: function (x, y, w, h) { return { width: w, height: h, data: new Uint8ClampedArray(w * h * 4) }; },
            putImageData: function () {}
          };
        }
        _recordMiss('canvas.' + type);
        return null;
      };
      this.toDataURL = function () { return 'data:image/png;base64,'; };
    }
  }
  Element.prototype = Object.create(Node.prototype);
  Element.prototype.setAttribute = function (k, v) { this._attrs[String(k).toLowerCase()] = String(v); if (k === 'id') this.id = String(v); if (k === 'class') this.className = String(v); };
  Element.prototype.getAttribute = function (k) { var lk = String(k).toLowerCase(); return Object.prototype.hasOwnProperty.call(this._attrs, lk) ? this._attrs[lk] : null; };
  Element.prototype.hasAttribute = function (k) { return Object.prototype.hasOwnProperty.call(this._attrs, String(k).toLowerCase()); };
  Element.prototype.removeAttribute = function (k) { delete this._attrs[String(k).toLowerCase()]; };
  Element.prototype.getBoundingClientRect = function () { return { x: 0, y: 0, top: 0, left: 0, right: 0, bottom: 0, width: 0, height: 0 }; };
  Element.prototype.focus = function () {};
  Element.prototype.blur = function () {};
  Element.prototype.click = function () {};
  Element.prototype.remove = function () { if (this.parentNode) this.parentNode.removeChild(this); };
  Element.prototype.querySelector = function () { return null; };
  Element.prototype.querySelectorAll = function () { return []; };
  Element.prototype.getElementsByTagName = function (tag) {
    var want = String(tag || '*').toUpperCase();
    var out = [];
    (function walk(n) {
      for (var i = 0; i < n.children.length; i++) {
        var c = n.children[i];
        if (want === '*' || c.tagName === want) out.push(c);
        walk(c);
      }
    })(this);
    return out;
  };
  Element.prototype.getElementsByClassName = function () { return []; };
  Element.prototype.append = function () { for (var i = 0; i < arguments.length; i++) if (typeof arguments[i] === 'object') this.appendChild(arguments[i]); };
  Element.prototype.cloneNode = function () { return new Element(this.tagName); };

  g.Node = Node;
  g.Element = Element;
  g.HTMLElement = Element;
  g.HTMLCanvasElement = Element;
  g.HTMLScriptElement = Element;
  g.HTMLIFrameElement = Element;

  // URL / Location
  function _parseUrl(raw) {
    var s = String(raw || 'https://www.youtube.com/');
    var m = s.match(/^([a-z][a-z0-9+.-]*:)\/\/([^\/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/i);
    var protocol = m ? m[1].toLowerCase() : 'https:';
    var host = m ? m[2] : 'www.youtube.com';
    var hp = host.split(':');
    return {
      href: s,
      protocol: protocol,
      host: host,
      hostname: hp[0] || host,
      port: hp[1] || '',
      pathname: (m && m[3]) || '/',
      search: (m && m[4]) || '',
      hash: (m && m[5]) || '',
      origin: protocol + '//' + host,
      toString: function () { return this.href; }
    };
  }
  g.URLSearchParams = function URLSearchParams(init) {
    this._pairs = [];
    if (typeof init === 'string') {
      var q = init.charAt(0) === '?' ? init.slice(1) : init;
      if (q) q.split('&').forEach(function (part) {
        var idx = part.indexOf('=');
        var k = idx >= 0 ? part.slice(0, idx) : part;
        var v = idx >= 0 ? part.slice(idx + 1) : '';
        this._pairs.push([decodeURIComponent(k.replace(/\+/g, ' ')), decodeURIComponent(v.replace(/\+/g, ' '))]);
      }, this);
    }
  };
  g.URLSearchParams.prototype.get = function (k) { for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === k) return this._pairs[i][1]; return null; };
  g.URLSearchParams.prototype.set = function (k, v) {
    for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === k) { this._pairs[i][1] = String(v); return; }
    this._pairs.push([String(k), String(v)]);
  };
  g.URLSearchParams.prototype.append = function (k, v) { this._pairs.push([String(k), String(v)]); };
  g.URLSearchParams.prototype.has = function (k) { return this.get(k) !== null; };
  g.URLSearchParams.prototype.toString = function () {
    return this._pairs.map(function (p) { return encodeURIComponent(p[0]) + '=' + encodeURIComponent(p[1]); }).join('&');
  };
  g.URL = function URL(input, base) {
    var full = String(input || '');
    if (base && !/^[a-z]+:\/\//i.test(full)) {
      var b = _parseUrl(base);
      full = full.charAt(0) === '/' ? b.origin + full : b.origin + '/' + full;
    }
    var p = _parseUrl(full);
    Object.assign(this, p);
    this.searchParams = new g.URLSearchParams(p.search);
  };
  g.URL.prototype.toString = function () { return this.href; };

  // Safe structuredClone implementation for sandboxed QuickJS scripts
  if (typeof g.structuredClone !== 'function') {
    g.structuredClone = function structuredClone(value) {
      var seen = new WeakMap();
      function clone(v) {
        if (v === null || typeof v !== 'object') return v;
        if (seen.has(v)) return seen.get(v);
        if (v instanceof Date) return new Date(v.getTime());
        if (v instanceof RegExp) return new RegExp(v.source, v.flags);
        if (v instanceof ArrayBuffer) return v.slice(0);
        if (ArrayBuffer.isView(v)) {
          var bufCopy = v.buffer.slice(v.byteOffset, v.byteOffset + v.byteLength);
          return new v.constructor(bufCopy);
        }
        if (v instanceof Map) {
          var m = new Map();
          seen.set(v, m);
          v.forEach(function (val, key) { m.set(clone(key), clone(val)); });
          return m;
        }
        if (v instanceof Set) {
          var s = new Set();
          seen.set(v, s);
          v.forEach(function (val) { s.add(clone(val)); });
          return s;
        }
        if (Array.isArray(v)) {
          var arr = [];
          seen.set(v, arr);
          for (var i = 0; i < v.length; i++) arr[i] = clone(v[i]);
          return arr;
        }
        var out = {};
        seen.set(v, out);
        var keys = Object.keys(v);
        for (var j = 0; j < keys.length; j++) out[keys[j]] = clone(v[keys[j]]);
        return out;
      }
      return clone(value);
    };
  }

  // Minimal DOMParser stub for lightweight XML/HTML scripts
  g.DOMParser = function DOMParser() {};
  g.DOMParser.prototype.parseFromString = function (raw) {
    var text = String(raw == null ? '' : raw);
    var parsedDoc = new Node(9, '#document');
    var pRoot = new Element('HTML');
    var pBody = new Element('BODY');
    pBody.textContent = text.replace(/<[^>]*>/g, '');
    pRoot.appendChild(pBody);
    parsedDoc.documentElement = pRoot;
    parsedDoc.body = pBody;
    parsedDoc.querySelector = function () { return null; };
    parsedDoc.querySelectorAll = function () { return []; };
    parsedDoc.getElementsByTagName = function (t) { return pRoot.getElementsByTagName(t); };
    return parsedDoc;
  };

  var _origin = __REINA_ORIGIN__ || 'https://www.youtube.com/';
  var _ua = __REINA_UA__ || 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36';
  g.location = _parseUrl(_origin);

  var docEl = new Element('HTML');
  var headEl = new Element('HEAD');
  var bodyEl = new Element('BODY');
  docEl.appendChild(headEl);
  docEl.appendChild(bodyEl);

  var document = new Node(9, '#document');
  document.documentElement = docEl;
  document.head = headEl;
  document.body = bodyEl;
  document.title = 'YouTube';
  document.cookie = '';
  document.referrer = '';
  document.readyState = 'complete';
  document.visibilityState = 'visible';
  document.hidden = false;
  document.compatMode = 'CSS1Compat';
  document.characterSet = 'UTF-8';
  document.domain = g.location.hostname;
  document.URL = g.location.href;
  document.location = g.location;
  document.defaultView = g;
  document.createElement = function (t) { return new Element(t); };
  document.createElementNS = function (ns, t) { return new Element(t); };
  document.createTextNode = function (t) { var n = new Node(3, '#text'); n._text = String(t == null ? '' : t); return n; };
  document.createComment = function (t) { var n = new Node(8, '#comment'); n._text = String(t == null ? '' : t); return n; };
  document.createDocumentFragment = function () { return new Node(11, '#document-fragment'); };
  document.createEvent = function (type) { return new Event(type); };
  document.getElementById = function (id) {
    var found = null;
    (function walk(n) {
      for (var i = 0; i < n.children.length && !found; i++) {
        var c = n.children[i];
        if (c.getAttribute('id') === id || c.id === id) { found = c; return; }
        walk(c);
      }
    })(docEl);
    return found;
  };
  document.getElementsByTagName = function (t) { return docEl.getElementsByTagName(t); };
  document.getElementsByClassName = function (c) { return docEl.getElementsByClassName(c); };
  document.querySelector = function () { return null; };
  document.querySelectorAll = function () { return []; };
  document.hasFocus = function () { return true; };
  g.document = document;
  g.Document = Node;

  g.navigator = {
    userAgent: _ua,
    appName: 'Netscape',
    appVersion: _ua.replace(/^Mozilla\//, ''),
    platform: 'Win32',
    vendor: 'Google Inc.',
    language: 'en-US',
    languages: ['en-US', 'en'],
    hardwareConcurrency: 4,
    deviceMemory: 4,
    maxTouchPoints: 0,
    onLine: true,
    cookieEnabled: true,
    webdriver: false,
    doNotTrack: null,
    plugins: [],
    mimeTypes: [],
    permissions: { query: function () { return Promise.resolve({ state: 'prompt' }); } },
    userAgentData: { brands: [], mobile: false, platform: 'Windows' },
    connection: { effectiveType: '4g', downlink: 10, rtt: 50, saveData: false }
  };

  g.screen = {
    width: 1920, height: 1080, availWidth: 1920, availHeight: 1040,
    colorDepth: 24, pixelDepth: 24,
    orientation: { angle: 0, type: 'landscape-primary' }
  };
  g.history = { length: 1, state: null, pushState: function () {}, replaceState: function () {}, back: function () {}, forward: function () {} };
  g.innerWidth = 1280; g.innerHeight = 720;
  g.outerWidth = 1280; g.outerHeight = 800;
  g.devicePixelRatio = 1;
  g.screenX = 0; g.screenY = 0; g.screenLeft = 0; g.screenTop = 0;
  g.pageXOffset = 0; g.pageYOffset = 0; g.scrollX = 0; g.scrollY = 0;

  var _winEt = new EventTarget();
  g.addEventListener = _winEt.addEventListener.bind(_winEt);
  g.removeEventListener = _winEt.removeEventListener.bind(_winEt);
  g.dispatchEvent = _winEt.dispatchEvent.bind(_winEt);
  g.matchMedia = function (q) {
    return { matches: false, media: String(q || ''), onchange: null, addListener: function () {}, removeListener: function () {}, addEventListener: function () {}, removeEventListener: function () {} };
  };
  g.getComputedStyle = function () { return { getPropertyValue: function () { return ''; } }; };
  g.MutationObserver = function MutationObserver() { this.observe = function () {}; this.disconnect = function () {}; this.takeRecords = function () { return []; }; };
  g.ResizeObserver = function ResizeObserver() { this.observe = function () {}; this.unobserve = function () {}; this.disconnect = function () {}; };
  g.IntersectionObserver = function IntersectionObserver() { this.observe = function () {}; this.unobserve = function () {}; this.disconnect = function () {}; };
  g.Image = function Image() { return new Element('IMG'); };
  g.Audio = function Audio() { return new Element('AUDIO'); };
  g.AbortController = function AbortController() { this.signal = { aborted: false, addEventListener: function () {}, removeEventListener: function () {} }; this.abort = function () { this.signal.aborted = true; }; };
  g.Headers = function Headers() { this._m = Object.create(null); };
  g.Blob = function Blob(parts, opts) { this.parts = parts || []; this.type = (opts && opts.type) || ''; this.size = 0; };
  g.XMLHttpRequest = function XMLHttpRequest() {
    this.readyState = 0; this.status = 0; this.responseText = '';
    this.open = function () { _recordMiss('XMLHttpRequest.open'); };
    this.setRequestHeader = function () {};
    this.send = function () {};
    this.abort = function () {};
  };

  g.window = g;
  g.self = g;
  g.top = g;
  g.parent = g;
  g.frames = g;
  g.globalThis = g;
})(globalThis);
)JS";

JSValue jsReinaLog(JSContext* ctx, JSValueConst, int argc, JSValueConst* argv) {
    const char* lvl = argc > 0 ? JS_ToCString(ctx, argv[0]) : "I";
    const char* msg = argc > 1 ? JS_ToCString(ctx, argv[1]) : "";
    emitLog(lvl ? lvl : "I", msg ? msg : "");
    if (argc > 0 && lvl) JS_FreeCString(ctx, lvl);
    if (argc > 1 && msg) JS_FreeCString(ctx, msg);
    return JS_UNDEFINED;
}

JSValue jsReinaNow(JSContext* ctx, JSValueConst, int, JSValueConst*) {
    return JS_NewFloat64(ctx, steadyNowMs());
}

JSValue jsReinaRandom(JSContext* ctx, JSValueConst, int argc, JSValueConst* argv) {
    int32_t len = 0;
    if (argc < 1 || JS_ToInt32(ctx, &len, argv[0]) != 0 || len <= 0) len = 0;
    if (len > 65536) len = 65536;
    std::vector<uint8_t> buf(static_cast<size_t>(len));
    static thread_local std::random_device rd;
    for (int32_t i = 0; i < len; ++i) buf[static_cast<size_t>(i)] = static_cast<uint8_t>(rd() & 0xFF);
    return JS_NewArrayBufferCopy(ctx, buf.data(), buf.size());
}

JSValue jsReinaB64Encode(JSContext* ctx, JSValueConst, int argc, JSValueConst* argv) {
    if (argc < 1) return JS_NewString(ctx, "");
    size_t len = 0;
    uint8_t* ptr = JS_GetArrayBuffer(ctx, &len, argv[0]);
    if (!ptr) return JS_NewString(ctx, "");
    std::string enc = base64Encode(ptr, len);
    return JS_NewStringLen(ctx, enc.data(), enc.size());
}

JSValue jsReinaB64Decode(JSContext* ctx, JSValueConst, int argc, JSValueConst* argv) {
    if (argc < 1) return JS_NewArrayBufferCopy(ctx, nullptr, 0);
    const char* s = JS_ToCString(ctx, argv[0]);
    std::string dec = s ? base64DecodeBinary(s) : std::string();
    if (s) JS_FreeCString(ctx, s);
    return JS_NewArrayBufferCopy(ctx, reinterpret_cast<const uint8_t*>(dec.data()), dec.size());
}

std::string replaceAll(std::string s, const std::string& from, const std::string& to) {
    size_t pos = 0;
    while ((pos = s.find(from, pos)) != std::string::npos) {
        s.replace(pos, from.size(), to);
        pos += to.size();
    }
    return s;
}

} // namespace

void setLogCallback(LogCallback cb) {
    std::lock_guard<std::mutex> l(gLogMu);
    gLogCb = cb;
}

struct Core::Impl {
    JSRuntime* rt = nullptr;
    JSContext* ctx = nullptr;
    double deadlineMs = 0;
    size_t memLimitBytes = 64u * 1024u * 1024u;
    std::string origin;
    std::string userAgent;

    static int interruptHandler(JSContext*, void* opaque) {
        auto* self = static_cast<Impl*>(opaque);
        return (self->deadlineMs > 0 && steadyNowMs() > self->deadlineMs) ? 1 : 0;
    }

    std::string readException() {
        JSValue ex = JS_GetException(ctx);
        std::string msg;
        const char* s = JS_ToCString(ctx, ex);
        if (s) {
            msg = s;
            JS_FreeCString(ctx, s);
        }
        JSValue stack = JS_GetPropertyStr(ctx, ex, "stack");
        if (!JS_IsUndefined(stack) && !JS_IsNull(stack)) {
            const char* st = JS_ToCString(ctx, stack);
            if (st && st[0]) {
                msg += " | ";
                msg += st;
            }
            if (st) JS_FreeCString(ctx, st);
        }
        JS_FreeValue(ctx, stack);
        JS_FreeValue(ctx, ex);
        return msg.substr(0, 600);
    }

    static JSValue evalExpr(JSContext* c, const char* expr) {
        return JS_Eval(c, expr, std::strlen(expr), "reina", JS_EVAL_TYPE_GLOBAL);
    }

    void pumpJobsAndTimers(int maxMs) {
        double end = steadyNowMs() + std::max(50, maxMs);
        deadlineMs = end + 1500.0;
        JSContext* jctx = nullptr;
        while (steadyNowMs() < end) {
            int rc;
            while ((rc = JS_ExecutePendingJob(rt, &jctx)) > 0) {
                if (steadyNowMs() >= end) break;
            }
            if (rc < 0) {
                emitLog("E", readException().c_str());
            }

            JSValue doneVal = evalExpr(ctx, "globalThis.__reina_job_done === true");
            bool done = !JS_IsException(doneVal) && JS_ToBool(ctx, doneVal) == 1;
            JS_FreeValue(ctx, doneVal);
            if (done) break;

            JSValue pendingVal = evalExpr(ctx, "globalThis.__reina_pending_timers ? __reina_pending_timers() : 0");
            int pending = 0;
            if (!JS_IsException(pendingVal)) JS_ToInt32(ctx, &pending, pendingVal);
            JS_FreeValue(ctx, pendingVal);
            if (pending <= 0) break;

            JSValue tickVal = evalExpr(ctx, "globalThis.__reina_tick ? __reina_tick() : 0");
            int waitMs = 1;
            if (!JS_IsException(tickVal)) JS_ToInt32(ctx, &waitMs, tickVal);
            JS_FreeValue(ctx, tickVal);
            if (waitMs > 1) {
                int sleepUs = std::min(waitMs, 15) * 1000;
                struct timespec ts{0, sleepUs * 1000L};
                nanosleep(&ts, nullptr);
            }
        }
    }

    int64_t heapUsed() const {
        if (!rt) return 0;
        JSMemoryUsage stats;
        JS_ComputeMemoryUsage(rt, &stats);
        return stats.memory_used_size;
    }

    std::string shimMissesJson() const {
        if (!ctx) return "[]";
        JSValue v = evalExpr(ctx, "JSON.stringify(Reina.shimMisses())");
        std::string out = "[]";
        if (!JS_IsException(v)) {
            const char* s = JS_ToCString(ctx, v);
            if (s) { out = s; JS_FreeCString(ctx, s); }
        } else {
            JSValue ex = JS_GetException(ctx);
            JS_FreeValue(ctx, ex);
        }
        JS_FreeValue(ctx, v);
        return out;
    }

    Impl(const std::string& orig, const std::string& ua, size_t memMb)
        : memLimitBytes(std::max<size_t>(16, memMb) * 1024u * 1024u), origin(orig), userAgent(ua) {
        rt = JS_NewRuntime();
        if (!rt) return;
        JS_SetMemoryLimit(rt, memLimitBytes);
        JS_SetMaxStackSize(rt, 4u * 1024u * 1024u);
        ctx = JS_NewContext(rt);
        if (!ctx) {
            JS_FreeRuntime(rt);
            rt = nullptr;
            return;
        }
        JS_SetInterruptHandler(rt, &Impl::interruptHandler, this);

        JSValue global = JS_GetGlobalObject(ctx);
        JS_SetPropertyStr(ctx, global, "__reina_log", JS_NewCFunction(ctx, jsReinaLog, "__reina_log", 2));
        JS_SetPropertyStr(ctx, global, "__reina_now", JS_NewCFunction(ctx, jsReinaNow, "__reina_now", 0));
        JS_SetPropertyStr(ctx, global, "__reina_random", JS_NewCFunction(ctx, jsReinaRandom, "__reina_random", 1));
        JS_SetPropertyStr(ctx, global, "__reina_b64encode", JS_NewCFunction(ctx, jsReinaB64Encode, "__reina_b64encode", 1));
        JS_SetPropertyStr(ctx, global, "__reina_b64decode", JS_NewCFunction(ctx, jsReinaB64Decode, "__reina_b64decode", 1));
        JS_FreeValue(ctx, global);

        std::string boot(kReinaBootstrapJs);
        boot = replaceAll(boot, "__REINA_ORIGIN__", json(origin).dump());
        boot = replaceAll(boot, "__REINA_UA__", json(userAgent).dump());

        deadlineMs = steadyNowMs() + 5000.0;
        JSValue res = JS_Eval(ctx, boot.c_str(), boot.size(), "reina_bootstrap.js", JS_EVAL_TYPE_GLOBAL);
        if (JS_IsException(res)) {
            emitLog("E", ("bootstrap failed: " + readException()).c_str());
        }
        JS_FreeValue(ctx, res);
        deadlineMs = 0;
    }

    ~Impl() {
        if (ctx) JS_FreeContext(ctx);
        if (rt) JS_FreeRuntime(rt);
    }
};

Core::Core(const std::string& origin, const std::string& userAgent, size_t memLimitMb)
    : d(new Impl(origin, userAgent, memLimitMb)) {}

Core::~Core() {
    delete d;
}

bool Core::valid() const {
    return d && d->rt && d->ctx;
}

EvalResult Core::eval(const std::string& code, int timeoutMs, bool globalScope) {
    EvalResult out;
    if (!valid()) {
        out.error = "Reina Core not initialized";
        return out;
    }
    int budget = std::max(500, timeoutMs);
    d->deadlineMs = steadyNowMs() + budget;

    if (globalScope) {
        JSValue v = JS_Eval(d->ctx, code.c_str(), code.size(), "reina_global.js", JS_EVAL_TYPE_GLOBAL);
        if (JS_IsException(v)) {
            out.error = d->readException();
        } else {
            const char* vs = JS_ToCString(d->ctx, v);
            if (vs) { out.value = vs; JS_FreeCString(d->ctx, vs); }
            out.ok = true;
        }
        JS_FreeValue(d->ctx, v);
        out.shimMisses = d->shimMissesJson();
        out.heapBytes = d->heapUsed();
        d->deadlineMs = 0;
        return out;
    }

    // Wrap script so synchronous return values AND returned Promises both settle cleanly via __reina_job_done.
    std::string wrapped =
        "globalThis.__reina_job_done = false;"
        "globalThis.__reina_job_val = '';"
        "globalThis.__reina_job_err = '';"
        "(function(){try{var __r=(async function(){" + code + "})();"
        "Promise.resolve(__r).then("
        "function(v){globalThis.__reina_job_val=(v===undefined?'':String(v));globalThis.__reina_job_done=true;},"
        "function(e){globalThis.__reina_job_err=String((e&&(e.stack||e.message))||e);globalThis.__reina_job_done=true;}"
        ");}catch(e){globalThis.__reina_job_err=String((e&&(e.stack||e.message))||e);globalThis.__reina_job_done=true;}})();";

    JSValue v = JS_Eval(d->ctx, wrapped.c_str(), wrapped.size(), "reina_eval.js", JS_EVAL_TYPE_GLOBAL);
    if (JS_IsException(v)) {
        out.error = d->readException();
        out.shimMisses = d->shimMissesJson();
        out.heapBytes = d->heapUsed();
        d->deadlineMs = 0;
        return out;
    }
    JS_FreeValue(d->ctx, v);

    d->pumpJobsAndTimers(budget);

    JSValue doneV = Impl::evalExpr(d->ctx, "globalThis.__reina_job_done === true");
    bool done = !JS_IsException(doneV) && JS_ToBool(d->ctx, doneV) == 1;
    JS_FreeValue(d->ctx, doneV);

    if (!done) {
        out.error = "Reina Engine timed out after " + std::to_string(budget / 1000) + "s";
    } else {
        JSValue errV = Impl::evalExpr(d->ctx, "globalThis.__reina_job_err || ''");
        const char* es = JS_ToCString(d->ctx, errV);
        std::string errStr = es ? es : "";
        if (es) JS_FreeCString(d->ctx, es);
        JS_FreeValue(d->ctx, errV);

        if (!errStr.empty()) {
            out.error = errStr.substr(0, 600);
        } else {
            JSValue valV = Impl::evalExpr(d->ctx, "globalThis.__reina_job_val || ''");
            const char* vs = JS_ToCString(d->ctx, valV);
            out.value = vs ? vs : "";
            if (vs) JS_FreeCString(d->ctx, vs);
            JS_FreeValue(d->ctx, valV);
            out.ok = true;
        }
    }

    JSValue ptV = Impl::evalExpr(d->ctx, "globalThis.__reina_pending_timers ? __reina_pending_timers() : 0");
    if (!JS_IsException(ptV)) JS_ToInt32(d->ctx, &out.pendingTimers, ptV);
    JS_FreeValue(d->ctx, ptV);

    out.shimMisses = d->shimMissesJson();
    out.heapBytes = d->heapUsed();
    d->deadlineMs = 0;
    return out;
}

std::string Core::statsJson() const {
    if (!valid()) return "{\"ok\":false}";
    auto misses = json::parse(d->shimMissesJson(), nullptr, false);
    if (misses.is_discarded()) misses = json::array();
    json j = {
        {"ok", true},
        {"core", kCoreVersion},
        {"engine", kEngineVersion},
        {"heapBytes", d->heapUsed()},
        {"memLimitBytes", static_cast<int64_t>(d->memLimitBytes)},
        {"shimMisses", misses},
    };
    return j.dump();
}

} // namespace reina

// ---- JNI Bridge for ReinaEngine.kt ----
namespace {

std::string rjstr(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* c = env->GetStringUTFChars(s, nullptr);
    if (!c) return {};
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_dev_sparkynox_sparkytube_extractor_ReinaEngine_nativeCreate(
    JNIEnv* env, jobject, jstring jorigin, jstring jua, jint jmemMb) {
    auto* core = new reina::Core(
        rjstr(env, jorigin),
        rjstr(env, jua),
        static_cast<size_t>(std::max<jint>(16, jmemMb)));
    if (!core->valid()) {
        delete core;
        return 0L;
    }
    return reinterpret_cast<jlong>(core);
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_sparkynox_sparkytube_extractor_ReinaEngine_nativeEval(
    JNIEnv* env, jobject, jlong handle, jstring jcode, jint jtimeoutMs, jboolean jglobalScope) {
    auto* core = reinterpret_cast<reina::Core*>(handle);
    if (!core) {
        json err = {{"ok", false}, {"error", "Reina Engine handle is closed"}};
        return newJString(env, err.dump());
    }
    reina::EvalResult r = core->eval(rjstr(env, jcode), static_cast<int>(jtimeoutMs), jglobalScope == JNI_TRUE);
    auto misses = json::parse(r.shimMisses, nullptr, false);
    if (misses.is_discarded()) misses = json::array();
    json j = {
        {"ok", r.ok},
        {"value", r.value},
        {"error", r.error},
        {"heapBytes", r.heapBytes},
        {"pendingTimers", r.pendingTimers},
        {"shimMisses", misses},
    };
    return newJString(env, j.dump(-1, ' ', false, json::error_handler_t::replace));
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_sparkynox_sparkytube_extractor_ReinaEngine_nativeStats(JNIEnv* env, jobject, jlong handle) {
    auto* core = reinterpret_cast<reina::Core*>(handle);
    if (!core) return newJString(env, "{\"ok\":false}");
    return newJString(env, core->statsJson());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_extractor_ReinaEngine_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    auto* core = reinterpret_cast<reina::Core*>(handle);
    delete core;
}
