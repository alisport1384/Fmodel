/* Local preview harness: mocks the Android bridge so the UI can be exercised in
 * any desktop browser (and during development). It is ignored inside the APK. */
(function () {
  'use strict';
  if (window.AAICLNative && window.AAICLNative.call) return; // real shell wins
  var seq = 1, pending = {}, listeners = {};
  var clones = [{ id: '11111111-1111-4111-8111-111111111111', name: 'فضای نمونه', prompt: '', createdAt: Date.now(), updatedAt: Date.now(), messages: [] }];
  var files = { '11111111-1111-4111-8111-111111111111': { 'notes.md': '# یادداشت\nسلام' } };

  window.__aaiclNativeResolve = window.__aaiclNativeResolve || function () {};
  window.__aaiclNativeEvent = function (name, payload) {
    (listeners[name] || []).forEach(function (fn) { try { fn(payload); } catch (e) {} });
  };
  function emit(name, payload) { window.__aaiclNativeEvent(name, payload); }

  window.AAICLNative = {
    call: function (id, method, paramsJson) {
      var params = {};
      try { params = JSON.parse(paramsJson || '{}'); } catch (e) {}
      var result = handle(method, params);
      setTimeout(function () {
        if (window.__aaiclNativeResolve) window.__aaiclNativeResolve(id, result);
      }, 15);
    }
  };

  function handle(method, p) {
    var now = Date.now();
    switch (method) {
      case 'store.list':
        return { clones: clones.map(function (c) {
          return { id: c.id, name: c.name, createdAt: c.createdAt, updatedAt: c.updatedAt,
            messages: (c.messages || []).length, files: Object.keys(files[c.id] || {}).length,
            preview: (c.messages && c.messages.length ? c.messages[c.messages.length - 1].content : '') };
        }) };
      case 'store.create': {
        var id = 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function (c) {
          var r = Math.random() * 16 | 0; return (c === 'x' ? r : (r & 3 | 8)).toString(16);
        });
        var c = { id: id, name: p.name || 'فضای من', prompt: p.prompt || '', createdAt: now, updatedAt: now, messages: [] };
        clones.unshift(c); files[id] = {};
        return { clone: c };
      }
      case 'store.read': {
        var found = clones.filter(function (c) { return c.id === p.id; })[0];
        return found ? { clone: JSON.parse(JSON.stringify(found)) } : { error: 'فضا پیدا نشد.' };
      }
      case 'store.save': {
        var t = clones.filter(function (c) { return c.id === p.id; })[0];
        if (t) t.messages = p.messages || [];
        return { ok: true };
      }
      case 'store.delete':
        clones = clones.filter(function (c) { return c.id !== p.id; }); delete files[p.id];
        return { ok: true };
      case 'fs.list': {
        var map = files[p.id] || {};
        var prefix = String(p.path || '');
        var rows = Object.keys(map).filter(function (k) { return !prefix || k.indexOf(prefix + '/') === 0; })
          .map(function (k) { return { path: k, dir: false, bytes: String(map[k]).length, modified: now }; });
        return { entries: rows };
      }
      case 'fs.read':
        return (files[p.id] || {})[p.path] != null ? { content: files[p.id][p.path] } : { error: 'فایل پیدا نشد.' };
      case 'fs.write': {
        files[p.id] = files[p.id] || {};
        var prev = files[p.id][p.path] || '';
        files[p.id][p.path] = p.append ? prev + (p.content || '') : (p.content || '');
        return { ok: true, path: p.path, bytes: files[p.id][p.path].length };
      }
      case 'fs.delete': {
        Object.keys(files[p.id] || {}).forEach(function (k) {
          if (k === p.path || k.indexOf(p.path + '/') === 0) delete files[p.id][k];
        });
        return { ok: true, deleted: p.path };
      }
      case 'fs.mkdir': return { ok: true, path: p.path };
      case 'file.saveImage': return { ok: true, name: p.name || 'aaicl-image.jpg', bytes: String(p.base64 || '').length, where: 'پیش‌نمایش' };
      case 'device.info':
        return { versionName: 'preview', versionCode: 0, sdk: 34, manufacturer: 'browser', model: 'desktop',
          package: 'preview', abis: ['arm64-v8a', 'armeabi-v7a'], ttsReady: true };
      case 'tts.isReady': return { ready: true, initializing: false };
      case 'tts.voices': return { ready: true, voices: [{ name: 'fa-IR-1', locale: 'fa-IR', language: 'fa', farsi: true, network: false }] };
      case 'tts.speak': return { ok: true };
      case 'tts.stop': return { ok: true };
      case 'app.ping': return { ok: true };
      default: return { error: 'متد ناشناخته: ' + method, unsupported: true };
    }
  }
})();
