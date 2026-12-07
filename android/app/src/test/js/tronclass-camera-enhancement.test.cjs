const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const assetPath = path.join(__dirname, "../../main/assets/tronclass_camera_enhancement.js");
const enhancementScript = fs.readFileSync(assetPath, "utf8");

class FakeElement {
  constructor(tagName) {
    this.tagName = tagName;
    this.children = [];
    this.attributes = {};
    this.listeners = new Map();
    this.style = { cssText: "", transform: "", transformOrigin: "" };
    this.parentElement = null;
    this.textContent = "";
    this.value = "";
    this.srcObject = null;
    this.id = "";
  }

  append(...children) {
    children.forEach((child) => {
      child.parentElement = this;
      this.children.push(child);
    });
  }

  addEventListener(name, callback) {
    const callbacks = this.listeners.get(name) || [];
    callbacks.push(callback);
    this.listeners.set(name, callbacks);
  }

  setAttribute(name, value) {
    this.attributes[name] = value;
  }

  remove() {
    if (!this.parentElement) return;
    this.parentElement.children = this.parentElement.children.filter((child) => child !== this);
    this.parentElement = null;
  }

  get isConnected() {
    return this.tagName === "body" || Boolean(this.parentElement && this.parentElement.isConnected);
  }
}

function createPage({ origin = "https://lnt.xmu.edu.cn", pathName = "/user/index", hash = "", zoomCapabilities = null, diagnosticsEnabled = false } = {}) {
  const timers = new Map();
  const diagnosticsMessages = [];
  const diagnosticConsole = { info: (message) => diagnosticsMessages.push(message) };
  let nextTimerId = 1;
  const body = new FakeElement("body");
  const videos = [];
  const requested = [];
  const applied = [];
  const trackListeners = new Map();
  const windowListeners = new Map();
  const documentListeners = new Map();
  const settings = { width: 1920, height: 1080, ...(zoomCapabilities ? { zoom: 1 } : {}) };
  let constraints = { width: { exact: 640 }, height: { exact: 480 } };
  const behavior = { request: null, apply: null };
  const track = {
    id: "camera-track",
    readyState: "live",
    getCapabilities: () => ({
      width: { min: 640, max: 2560 },
      height: { min: 480, max: 1440 },
      ...(zoomCapabilities ? { zoom: zoomCapabilities } : {}),
    }),
    getSettings: () => ({ ...settings }),
    getConstraints: () => constraints,
    applyConstraints: async (next) => {
      applied.push(next);
      if (behavior.apply) await behavior.apply(next);
      else if (typeof next.zoom === "number") settings.zoom = next.zoom;
      constraints = next;
    },
    addEventListener: (name, callback) => trackListeners.set(name, callback),
    removeEventListener: (name, callback) => { if (trackListeners.get(name) === callback) trackListeners.delete(name); },
    stop() { this.readyState = "ended"; },
  };
  const stream = { getVideoTracks: () => [track], getTracks: () => [track] };
  const document = {
    body,
    documentElement: body,
    createElement: (tagName) => new FakeElement(tagName),
    querySelectorAll: (selector) => selector === "video" ? videos.filter((video) => video.isConnected) : [],
    addEventListener: (name, callback) => documentListeners.set(name, callback),
    getElementById(id) {
      const pending = [...body.children];
      while (pending.length > 0) {
        const node = pending.pop();
        if (node.id === id) return node;
        pending.push(...node.children);
      }
      return null;
    },
  };
  const window = {
    location: { origin, pathname: pathName, hash },
    console: diagnosticConsole,
    ...(diagnosticsEnabled ? { __XMU_CAMERA_DIAGNOSTICS__: true } : {}),
    setInterval(callback) {
      const id = nextTimerId++;
      timers.set(id, callback);
      return id;
    },
    clearInterval: (id) => timers.delete(id),
    addEventListener: (name, callback) => windowListeners.set(name, callback),
    removeEventListener: (name, callback) => { if (windowListeners.get(name) === callback) windowListeners.delete(name); },
  };
  const navigator = {
    mediaDevices: {
      async getUserMedia(constraints) {
        requested.push(constraints);
        return behavior.request ? behavior.request(constraints) : stream;
      },
    },
  };
  const context = vm.createContext({ window, document, navigator, console: diagnosticConsole, setTimeout, clearTimeout });
  return { context, document, window, navigator, stream, track, videos, requested, applied, trackListeners, timers, diagnosticsMessages, settings, behavior, windowListeners, documentListeners };
}

function attachVideo(page, stream = page.stream) {
  const video = new FakeElement("video");
  video.srcObject = stream;
  page.videos.push(video);
  page.document.body.append(video);
  return video;
}

function zoomControl(page) { return page.document.getElementById("__xmuCameraZoomControl"); }
function scan(page) { [...page.timers.values()].forEach((callback) => callback()); }
function flush() { return new Promise((resolve) => setImmediate(resolve)); }
function setZoom(page, value) {
  const slider = zoomControl(page).children[0].children[2];
  slider.value = String(value);
  slider.listeners.get("input")[0]();
}
function constraintError() { return Object.assign(new Error("unsupported size"), { name: "OverconstrainedError", constraint: "width" }); }
function legacyRequest(page, name, constraints) {
  return new Promise((resolve, reject) => page.navigator[name](constraints, resolve, reject));
}
function useLegacyEntries(page, names) {
  delete page.navigator.mediaDevices;
  for (const name of names) {
    page.navigator[name] = (constraints, success, failure) => {
      page.requested.push(constraints);
      Promise.resolve().then(() => page.behavior.request ? page.behavior.request(constraints) : page.stream).then(success, failure);
    };
  }
}

test("requests HD constraints and exposes digital zoom when WebView has no PTZ capability", async () => {
  const page = createPage();
  const video = new FakeElement("video");
  video.srcObject = page.stream;
  page.videos.push(video);
  page.document.body.append(video);

  vm.runInContext(enhancementScript, page.context);
  await page.navigator.mediaDevices.getUserMedia({ video: { width: { exact: 640 }, height: { exact: 480 } } });

  assert.equal(page.requested.length, 1);
  assert.deepEqual(JSON.parse(JSON.stringify(page.requested[0].video.width)), { min: 1280, ideal: 1920 });
  assert.deepEqual(JSON.parse(JSON.stringify(page.requested[0].video.height)), { min: 720, ideal: 1080 });
  assert.ok(page.applied.some((constraints) => constraints.width.ideal === 1920 && constraints.height.ideal === 1080));

  const control = page.document.getElementById("__xmuCameraZoomControl");
  assert.ok(control, "zoom controls must not depend on getCapabilities().zoom");
  assert.match(control.children[1].textContent, /数字缩放.*1920×1080/);
  const slider = control.children[0].children[2];
  slider.value = "2.5";
  slider.listeners.get("input")[0]();
  await new Promise((resolve) => setImmediate(resolve));

  assert.equal(video.style.transform, "scale(2.5)");
  const syncVideoStyles = page.timers.values().next().value;
  assert.equal(typeof syncVideoStyles, "function");
  syncVideoStyles();
  assert.equal(video.style.transform, "scale(2.5)");
  assert.match(control.children[1].textContent, /数字缩放/);
});

test("keeps the page untouched outside the trusted non-login origin", () => {
  const page = createPage({ pathName: "/login" });
  const original = page.navigator.mediaDevices.getUserMedia;
  vm.runInContext(enhancementScript, page.context);
  assert.equal(page.navigator.mediaDevices.getUserMedia, original);
  assert.equal(page.document.getElementById("__xmuCameraZoomControl"), null);
});

test("mobile scanner origin adopts an already running preview after injection", async () => {
  const page = createPage({ origin: "https://c-mobile.xmu.edu.cn", pathName: "/scanner" });
  page.settings.width = 480;
  page.settings.height = 640;
  page.track.getConstraints = () => ({ facingMode: "environment" });
  const video = attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  assert.equal(page.window.__xmuCameraEnhancementInstalled, true);
  assert.ok(zoomControl(page));
  assert.equal(page.applied[0].width.ideal, 1920);
  assert.equal(page.applied[0].height.ideal, 1080);
  assert.equal(page.applied[0].facingMode, "environment");
  setZoom(page, 2);
  await flush();
  assert.equal(video.style.transform, "scale(2)");
});

test("mobile home installs the camera entry before a SPA transition to scanner", async () => {
  const page = createPage({ origin: "https://c-mobile.xmu.edu.cn", pathName: "/" });
  const original = page.navigator.mediaDevices.getUserMedia;
  vm.runInContext(enhancementScript, page.context);
  assert.notEqual(page.navigator.mediaDevices.getUserMedia, original);
  page.window.location.pathname = "/scanner";
  await page.navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment" } });
  assert.equal(page.requested[0].video.width.ideal, 1920);
  assert.ok(zoomControl(page));
});

test("camera injection excludes login routes, other campus hosts, suffixes, HTTP and alternate ports", () => {
  for (const options of [
    { origin: "https://c-mobile.xmu.edu.cn", pathName: "/login" },
    { origin: "https://c-mobile.xmu.edu.cn", pathName: "/", hash: "#/login" },
    { origin: "https://lnt.xmu.edu.cn", pathName: "/", hash: "#/login" },
    { origin: "http://c-mobile.xmu.edu.cn", pathName: "/scanner" },
    { origin: "https://c-mobile.xmu.edu.cn:8443", pathName: "/scanner" },
    { origin: "https://c-mobile.xmu.edu.cn.evil.example", pathName: "/scanner" },
    { origin: "https://sub.c-mobile.xmu.edu.cn", pathName: "/scanner" },
    { origin: "https://other.xmu.edu.cn", pathName: "/scanner" },
  ]) {
    const page = createPage(options);
    const original = page.navigator.mediaDevices.getUserMedia;
    attachVideo(page);
    vm.runInContext(enhancementScript, page.context);
    assert.equal(page.navigator.mediaDevices.getUserMedia, original, JSON.stringify(options));
    assert.equal(page.window.__xmuCameraEnhancementInstalled, undefined);
    assert.equal(zoomControl(page), null);
    assert.equal(page.timers.size, 0);
  }
});

test("uses camera hardware zoom when capabilities are exposed", async () => {
  const page = createPage({ zoomCapabilities: { min: 1, max: 5, step: 0.1 } });
  vm.runInContext(enhancementScript, page.context);
  await page.navigator.mediaDevices.getUserMedia({ video: true });

  const control = page.document.getElementById("__xmuCameraZoomControl");
  assert.ok(control);
  const slider = control.children[0].children[2];
  slider.value = "2";
  slider.listeners.get("input")[0]();
  await new Promise((resolve) => setImmediate(resolve));
  assert.ok(page.applied.some((constraints) => constraints.advanced && constraints.advanced.some((item) => item.zoom === 2)));
});

test("emits sanitized camera diagnostics only when the debug flag is enabled", async () => {
  const page = createPage({ diagnosticsEnabled: true });
  vm.runInContext(enhancementScript, page.context);
  await page.navigator.mediaDevices.getUserMedia({
    video: {
      width: { exact: 640 },
      height: { exact: 480 },
      deviceId: { exact: "private-camera-id" },
    },
  });

  const prefix = "[XMU_CAMERA_DIAG] ";
  const events = page.diagnosticsMessages.map((message) => {
    assert.ok(message.startsWith(prefix));
    return JSON.parse(message.slice(prefix.length));
  });
  const request = events.find((event) => event.event === "get_user_media_request");
  const success = events.find((event) => event.event === "get_user_media_success");
  const zoom = events.find((event) => event.event === "zoom_control_ready");
  assert.deepEqual(request.original.width, { exact: 640 });
  assert.deepEqual(request.enhanced.width, { min: 1280, ideal: 1920 });
  assert.equal(success.tracks[0].settings.width, 1920);
  assert.equal(success.tracks[0].settings.height, 1080);
  assert.equal(zoom.mode, "digital");
  assert.ok(!page.diagnosticsMessages.join("\n").includes("private-camera-id"));

  const quietPage = createPage();
  vm.runInContext(enhancementScript, quietPage.context);
  await quietPage.navigator.mediaDevices.getUserMedia({ video: true });
  assert.equal(quietPage.diagnosticsMessages.length, 0);
});

for (const entry of ["getUserMedia", "webkitGetUserMedia"]) {
  test(`enhances the ${entry} callback entry and keeps error callbacks`, async () => {
    const page = createPage();
    useLegacyEntries(page, [entry]);
    vm.runInContext(enhancementScript, page.context);
    assert.equal(await legacyRequest(page, entry, { video: true }), page.stream);
    assert.equal(page.requested[0].video.width.ideal, 1920);
    assert.ok(zoomControl(page));
    const denied = Object.assign(new Error("denied"), { name: "NotAllowedError" });
    page.behavior.request = () => { throw denied; };
    await assert.rejects(legacyRequest(page, entry, { video: true }), (error) => error === denied);
    assert.equal(page.requested.length, 2, "permission failures must not retry");
  });
}

test("site rebinding getUserMedia to webkit retains the enhancement", async () => {
  const page = createPage();
  useLegacyEntries(page, ["getUserMedia", "webkitGetUserMedia"]);
  vm.runInContext(enhancementScript, page.context);
  page.navigator.getUserMedia = page.navigator.webkitGetUserMedia.bind(page.navigator);
  await legacyRequest(page, "getUserMedia", { video: { width: { exact: 640 }, height: { max: 480 } } });
  assert.equal(page.requested.length, 1);
  assert.equal(page.requested[0].video.width.ideal, 1920);
  assert.equal(page.requested[0].video.height.max, 1080);
  assert.ok(zoomControl(page));
});

test("late injection adopts an existing live video and repeated scans do not reset zoom", async () => {
  const page = createPage();
  const stream = await page.navigator.mediaDevices.getUserMedia({ video: true });
  const video = attachVideo(page, stream);
  vm.runInContext(enhancementScript, page.context);
  const control = zoomControl(page);
  assert.ok(control);
  setZoom(page, 2);
  await flush();
  const calls = page.applied.length;
  scan(page);
  vm.runInContext(enhancementScript, page.context);
  assert.equal(zoomControl(page), control);
  assert.equal(video.style.transform, "scale(2)");
  assert.equal(page.applied.length, calls);
  assert.equal(page.timers.size, 1);
});

test("discovers late srcObject from a saved native entry and late mounted preview", async () => {
  const page = createPage();
  const savedEntry = page.navigator.mediaDevices.getUserMedia;
  vm.runInContext(enhancementScript, page.context);
  const video = attachVideo(page, null);
  scan(page);
  assert.equal(zoomControl(page), null);
  video.srcObject = await savedEntry({ video: true });
  page.documentListeners.get("loadedmetadata")();
  assert.ok(zoomControl(page));
  setZoom(page, 2.5);
  await flush();
  const replacement = attachVideo(page);
  scan(page);
  assert.equal(replacement.style.transform, "scale(2.5)");
});

test("waits for preview binding before reporting digital zoom applied", async () => {
  const page = createPage();
  vm.runInContext(enhancementScript, page.context);
  await page.navigator.mediaDevices.getUserMedia({ video: true });
  setZoom(page, 3);
  await flush();
  assert.equal(zoomControl(page).children[0].children[4].textContent, "1.0×");
  assert.match(zoomControl(page).children[1].textContent, /等待相机画面/);
  const video = attachVideo(page);
  scan(page);
  assert.equal(video.style.transform, "scale(3)");
  assert.equal(zoomControl(page).children[0].children[4].textContent, "3.0×");
});

test("relaxes low exact/max together while preserving other camera constraints and inputs", async () => {
  const page = createPage();
  const original = {
    audio: false,
    video: {
      width: { exact: 640, max: 640 }, height: { min: 240, ideal: 480, max: 480 },
      facingMode: { exact: "environment" }, deviceId: { exact: "selected-camera" },
      frameRate: { max: 24 }, aspectRatio: { ideal: 4 / 3 }, advanced: [{ torch: false }],
    },
  };
  const snapshot = JSON.stringify(original);
  vm.runInContext(enhancementScript, page.context);
  await page.navigator.mediaDevices.getUserMedia(original);
  const requested = page.requested[0];
  assert.ok(requested.video.width.min <= requested.video.width.max);
  assert.ok(requested.video.height.min <= requested.video.height.max);
  assert.equal(requested.video.width.max, 1920);
  assert.equal(requested.video.height.max, 1080);
  for (const field of ["facingMode", "deviceId", "frameRate", "aspectRatio", "advanced"]) {
    assert.equal(requested.video[field], original.video[field]);
  }
  assert.equal(requested.audio, false);
  assert.equal(JSON.stringify(original), snapshot);
});

for (const legacy of [false, true]) {
  test(`${legacy ? "legacy" : "modern"} HD request retries compatible ideals before original low exact`, async () => {
    const page = createPage();
    if (legacy) useLegacyEntries(page, ["webkitGetUserMedia"]);
    page.behavior.request = (constraints) => {
      if (constraints.video.width.min) throw constraintError();
      return page.stream;
    };
    vm.runInContext(enhancementScript, page.context);
    const input = { video: { width: { exact: 640 }, height: { exact: 480 }, facingMode: "environment" } };
    if (legacy) await legacyRequest(page, "webkitGetUserMedia", input);
    else await page.navigator.mediaDevices.getUserMedia(input);
    assert.equal(page.requested.length, 2);
    assert.deepEqual(JSON.parse(JSON.stringify(page.requested[1].video.width)), { ideal: 1920 });
    assert.deepEqual(JSON.parse(JSON.stringify(page.requested[1].video.height)), { ideal: 1080 });
    assert.equal(page.requested[1].video.facingMode, "environment");
    assert.ok(zoomControl(page));
  });
}

test("retains the original capture as the final constraint fallback and returns non-constraint failures", async () => {
  const page = createPage();
  const input = { video: { width: { exact: 640 }, height: { exact: 480 } } };
  page.behavior.request = (constraints) => {
    if (constraints !== input) throw constraintError();
    return page.stream;
  };
  vm.runInContext(enhancementScript, page.context);
  assert.equal(await page.navigator.mediaDevices.getUserMedia(input), page.stream);
  assert.equal(page.requested.length, 3);
  assert.equal(page.requested[2], input);
  const busy = Object.assign(new Error("busy"), { name: "NotReadableError" });
  page.behavior.request = () => { throw busy; };
  await assert.rejects(page.navigator.mediaDevices.getUserMedia(input), (error) => error === busy);
  assert.equal(page.requested.length, 4);
});

test("adopted low-resolution tracks retry ideal settings without repeating failed upgrades on every scan", async () => {
  const page = createPage();
  page.behavior.apply = (constraints) => {
    if (constraints.width.min) throw constraintError();
    page.settings.width = 960;
    page.settings.height = 540;
  };
  attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  await flush();
  scan(page);
  scan(page);
  assert.equal(page.applied.length, 2);
  assert.deepEqual(JSON.parse(JSON.stringify(page.applied[1].width)), { ideal: 1920 });
  assert.match(zoomControl(page).children[1].textContent, /960×540/);
});

test("pagehide cleans up and pageshow re-adopts live previews without duplicate timers", async () => {
  const page = createPage();
  const video = attachVideo(page);
  video.style.transform = "scaleX(-1)";
  vm.runInContext(enhancementScript, page.context);
  setZoom(page, 2);
  await flush();
  assert.equal(video.style.transform, "scaleX(-1) scale(2)");
  page.windowListeners.get("pagehide")();
  page.windowListeners.get("pagehide")();
  assert.equal(page.timers.size, 0);
  assert.equal(zoomControl(page), null);
  assert.equal(video.style.transform, "scaleX(-1)");
  page.windowListeners.get("pageshow")();
  page.windowListeners.get("pageshow")();
  assert.equal(page.timers.size, 1);
  assert.ok(zoomControl(page));
  assert.equal(page.applied.length, 1);
});

test("track.stop without an ended event removes controls; a new stream can reopen", async () => {
  const page = createPage();
  const video = attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  setZoom(page, 2);
  await flush();
  const oldSlider = zoomControl(page).children[0].children[2];
  page.track.readyState = "ended";
  oldSlider.value = "3";
  oldSlider.listeners.get("input")[0]();
  scan(page);
  assert.equal(zoomControl(page), null);
  assert.equal(video.style.transform, "");
  const next = createPage();
  video.srcObject = next.stream;
  scan(page);
  assert.ok(zoomControl(page));
  assert.equal(page.window.__xmuCameraZoomController.track, next.track);
});

test("a stopped track with a pending hardware zoom cannot update or replace a reopened control", async () => {
  const page = createPage({ zoomCapabilities: { min: 1, max: 5, step: 0.1 } });
  const video = attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  await flush();
  let finish;
  page.behavior.apply = () => new Promise((resolve) => { finish = resolve; });
  setZoom(page, 2);
  await flush();
  assert.equal(typeof finish, "function");
  setZoom(page, 3);
  page.track.readyState = "ended";
  page.trackListeners.get("ended")();
  const next = createPage();
  video.srcObject = next.stream;
  scan(page);
  const reopened = zoomControl(page);
  finish();
  await flush();
  assert.equal(zoomControl(page), reopened);
  assert.equal(reopened.children[0].children[4].textContent, "1.0×");
  assert.equal(page.applied.length, 2, "ending must not recurse or schedule another zoom");
});

test("hardware zoom shows device readback, including rounded values, without retry loops", async () => {
  const page = createPage({ zoomCapabilities: { min: 1, max: 5, step: 0.1 } });
  attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  await flush();
  page.behavior.apply = (constraints) => { if (constraints.zoom) page.settings.zoom = 2.5; };
  setZoom(page, 2.6);
  assert.equal(zoomControl(page).children[0].children[4].textContent, "1.0×", "pending requests must not claim success");
  await flush();
  assert.equal(zoomControl(page).children[0].children[4].textContent, "2.5×");
  assert.equal(zoomControl(page).children[0].children[2].value, "2.5");
  assert.equal(page.applied.length, 2);
});

test("ignored hardware zoom falls back to visible digital scaling", async () => {
  const page = createPage({ zoomCapabilities: { min: 1, max: 5, step: 0.1 } });
  const video = attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  await flush();
  page.behavior.apply = async () => {};
  setZoom(page, 3);
  await flush();
  assert.equal(page.settings.zoom, 1);
  assert.equal(video.style.transform, "scale(3)");
  assert.match(zoomControl(page).children[1].textContent, /数字缩放/);
  assert.equal(zoomControl(page).children[0].children[4].textContent, "3.0×");
});

for (const rejects of [false, true]) {
  test(`hardware zoom ${rejects ? "rejection" : "ignored request"} at 2x must not compound or falsely reset the picture`, async () => {
    const page = createPage({ zoomCapabilities: { min: 1, max: 5, step: 0.1 } });
    const video = attachVideo(page);
    vm.runInContext(enhancementScript, page.context);
    await flush();
    setZoom(page, 2);
    await flush();
    assert.equal(page.settings.zoom, 2);
    page.behavior.apply = async () => { if (rejects) throw new Error("zoom unavailable"); };
    setZoom(page, 3);
    await flush();
    assert.equal(video.style.transform, "", "must not apply another 3x over the existing camera zoom");
    assert.equal(zoomControl(page).children[0].children[4].textContent, "2.0×");
    setZoom(page, 1);
    await flush();
    assert.equal(page.settings.zoom, 2);
    assert.equal(zoomControl(page).children[0].children[4].textContent, "2.0×", "a failed hardware reset must not claim 1x");
    page.behavior.apply = null;
    setZoom(page, 1);
    await flush();
    assert.equal(page.settings.zoom, 1, "a later working hardware reset remains available");
    assert.equal(zoomControl(page).children[0].children[4].textContent, "1.0×");
  });
}

test("missing hardware readback cannot claim an unverified digital baseline", async () => {
  const page = createPage({ zoomCapabilities: { min: 1, max: 5, step: 0.1 } });
  const video = attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  await flush();
  setZoom(page, 2);
  await flush();
  page.behavior.apply = async () => { delete page.settings.zoom; };
  setZoom(page, 3);
  await flush();
  assert.equal(video.style.transform, "");
  assert.equal(zoomControl(page).children[0].children[4].textContent, "2.0×");
});

test("the newest requested hardware zoom wins after an in-flight request", async () => {
  const page = createPage({ zoomCapabilities: { min: 1, max: 5, step: 0.1 } });
  attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  await flush();
  let finish;
  page.behavior.apply = (constraints) => new Promise((resolve) => {
    finish = () => { page.settings.zoom = constraints.zoom; resolve(); };
  });
  setZoom(page, 2);
  await flush();
  setZoom(page, 4);
  finish();
  await flush();
  assert.equal(page.applied[2].zoom, 4);
  finish();
  await flush();
  assert.equal(zoomControl(page).children[0].children[4].textContent, "4.0×");
  assert.equal(page.applied.length, 3);
});

test("idle digital controls preserve later site mirror changes and release their styles at 1x", async () => {
  const page = createPage();
  const video = attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  scan(page);
  video.style.transform = "scaleX(-1)";
  video.style.transformOrigin = "left top";
  scan(page);
  assert.equal(video.style.transform, "scaleX(-1)");
  assert.equal(video.style.transformOrigin, "left top");
  setZoom(page, 2);
  await flush();
  assert.equal(video.style.transform, "scaleX(-1) scale(2)");
  setZoom(page, 1);
  await flush();
  assert.equal(video.style.transform, "scaleX(-1)");
  assert.equal(video.style.transformOrigin, "left top");
  video.style.transform = "rotate(90deg)";
  scan(page);
  assert.equal(video.style.transform, "rotate(90deg)");
});

test("resolution upgrades preserve an explicitly selected focus mode", async () => {
  const page = createPage();
  page.track.getCapabilities = () => ({ focusMode: ["manual", "continuous"] });
  page.track.getConstraints = () => ({ focusMode: "manual", focusDistance: 2 });
  attachVideo(page);
  vm.runInContext(enhancementScript, page.context);
  await flush();
  assert.equal(page.applied[0].focusMode, "manual");
  assert.equal(page.applied[0].focusDistance, 2);
  assert.equal(page.applied[0].advanced, undefined);
});

function mainCameraDevices() {
  return [
    { kind: "videoinput", label: "camera 1, facing front", deviceId: "private-front-id" },
    { kind: "videoinput", label: "camera 4, facing back", deviceId: "private-tele-id" },
    { kind: "videoinput", label: "camera 3, facing back", deviceId: "private-other-id" },
    { kind: "videoinput", label: "camera 0, facing back", deviceId: "private-main-id" },
  ];
}

test("selects labeled rear camera zero before capture rather than the first environment device", async () => {
  const page = createPage({ diagnosticsEnabled: true });
  page.navigator.mediaDevices.enumerateDevices = async () => mainCameraDevices();
  vm.runInContext(enhancementScript, page.context);
  await page.navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment", frameRate: 24 } });
  assert.equal(page.requested.length, 1);
  assert.equal(page.requested[0].video.deviceId.exact, "private-main-id");
  assert.equal(page.requested[0].video.facingMode, "environment");
  assert.equal(page.requested[0].video.frameRate, 24);
  assert.ok(page.diagnosticsMessages.some((message) => message.includes("main_camera_selected")));
  assert.ok(!page.diagnosticsMessages.join("\n").includes("private-main-id"));
  assert.ok(!page.diagnosticsMessages.join("\n").includes("camera 0"));
});

test("after first permission stops the temporary camera and returns the selected main stream", async () => {
  const page = createPage();
  const main = createPage();
  let permissionGranted = false;
  page.navigator.mediaDevices.enumerateDevices = async () => permissionGranted ? mainCameraDevices() : [];
  page.behavior.request = (constraints) => {
    permissionGranted = true;
    if (constraints.video.deviceId) {
      assert.equal(page.track.readyState, "ended", "temporary rear camera must be released before opening another");
      return main.stream;
    }
    return page.stream;
  };
  vm.runInContext(enhancementScript, page.context);
  const stream = await page.navigator.mediaDevices.getUserMedia({ audio: false, video: { facingMode: "environment" } });
  assert.equal(stream, main.stream);
  assert.equal(page.requested.length, 2);
  assert.equal(page.requested[1].video.deviceId.exact, "private-main-id");
  assert.equal(page.window.__xmuCameraZoomController.track, main.track);
  assert.equal(page.applied.length, 0, "temporary camera must never get a control or an upgrade");
});

test("camera selection leaves explicit device and front camera intentions intact", async () => {
  for (const video of [
    { deviceId: { exact: "chosen-id" }, facingMode: "environment" },
    { deviceId: { ideal: "chosen-id" } },
    { facingMode: "user" }, { facingMode: { ideal: "user" } }, { facingMode: { exact: "user" } },
    { facingMode: { ideal: ["user", "environment"] } },
    { advanced: [{ facingMode: "user" }] }, { advanced: [{ deviceId: "chosen-id" }] },
  ]) {
    const page = createPage();
    let enumerations = 0;
    page.navigator.mediaDevices.enumerateDevices = async () => { enumerations += 1; return mainCameraDevices(); };
    vm.runInContext(enhancementScript, page.context);
    await page.navigator.mediaDevices.getUserMedia({ video });
    assert.equal(enumerations, 0);
    assert.equal(page.requested.length, 1);
    for (const field of ["deviceId", "facingMode", "advanced"]) {
      if (field in video) assert.equal(page.requested[0].video[field], video[field]);
    }
  }
});

test("unrecognized labels and enumeration errors keep the original camera choice", async () => {
  for (const enumerateDevices of [
    async () => [{ kind: "videoinput", label: "Rear camera", deviceId: "unknown-id" }],
    async () => [{ kind: "videoinput", label: "camera 10, facing back", deviceId: "unknown-id" }],
    async () => { throw new Error("enumeration unavailable"); },
  ]) {
    const page = createPage();
    page.navigator.mediaDevices.enumerateDevices = enumerateDevices;
    vm.runInContext(enhancementScript, page.context);
    await page.navigator.mediaDevices.getUserMedia({ video: true });
    assert.equal(page.requested.length, 1);
    assert.equal(page.requested[0].video.deviceId, undefined);
    assert.equal(page.track.readyState, "live");
  }
});

for (const errorName of ["NotReadableError", "AbortError"]) {
test(`main camera ${errorName} reopens the original choice after releasing a temporary stream`, async () => {
  const page = createPage();
  const fallback = createPage();
  let enumerations = 0;
  page.navigator.mediaDevices.enumerateDevices = async () => ++enumerations === 1 ? [] : mainCameraDevices();
  page.behavior.request = (constraints) => {
    if (constraints.video.deviceId) throw Object.assign(new Error("camera unavailable"), { name: errorName });
    return page.requested.length === 1 ? page.stream : fallback.stream;
  };
  vm.runInContext(enhancementScript, page.context);
  const stream = await page.navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment" } });
  assert.equal(stream, fallback.stream);
  assert.equal(page.track.readyState, "ended");
  assert.equal(page.requested.length, 3);
  assert.equal(page.requested[2].video.deviceId, undefined);
  assert.equal(fallback.track.readyState, "live");
});
}

test("selection is retained through resolution retries and falls back only after device-specific attempts fail", async () => {
  const page = createPage();
  page.navigator.mediaDevices.enumerateDevices = async () => mainCameraDevices();
  page.behavior.request = (constraints) => {
    if (constraints.video.deviceId) throw constraintError();
    return page.stream;
  };
  vm.runInContext(enhancementScript, page.context);
  await page.navigator.mediaDevices.getUserMedia({ video: true });
  assert.equal(page.requested.length, 4);
  assert.ok(page.requested.slice(0, 3).every((constraints) => constraints.video.deviceId.exact === "private-main-id"));
  assert.equal(page.requested[3].video.deviceId, undefined);
});

test("legacy callback entry also selects the main rear camera", async () => {
  const page = createPage();
  const devices = page.navigator.mediaDevices;
  useLegacyEntries(page, ["webkitGetUserMedia"]);
  page.navigator.mediaDevices = { enumerateDevices: async () => mainCameraDevices() };
  vm.runInContext(enhancementScript, page.context);
  assert.equal(await legacyRequest(page, "webkitGetUserMedia", { video: true }), page.stream);
  assert.equal(page.requested[0].video.deviceId.exact, "private-main-id");
  assert.equal(devices.getUserMedia === page.navigator.mediaDevices.getUserMedia, false);
});

test("pagehide cancels a pending enumeration and immediately stops the unreturned temporary stream", async () => {
  const page = createPage();
  let finishEnumeration;
  let enumerations = 0;
  page.navigator.mediaDevices.enumerateDevices = () => ++enumerations === 1 ? Promise.resolve([]) : new Promise((resolve) => { finishEnumeration = resolve; });
  vm.runInContext(enhancementScript, page.context);
  const capture = page.navigator.mediaDevices.getUserMedia({ video: true });
  const rejected = assert.rejects(capture, { name: "AbortError" });
  await flush();
  assert.equal(page.track.readyState, "live");
  page.windowListeners.get("pagehide")();
  assert.equal(page.track.readyState, "ended");
  page.windowListeners.get("pageshow")();
  finishEnumeration(mainCameraDevices());
  await rejected;
  assert.equal(page.requested.length, 1);
  assert.equal(zoomControl(page), null);
});

test("a main stream arriving after pagehide is stopped and never handed to the old caller", async () => {
  const page = createPage();
  let finishCapture;
  page.navigator.mediaDevices.enumerateDevices = async () => mainCameraDevices();
  page.behavior.request = () => new Promise((resolve) => { finishCapture = resolve; });
  vm.runInContext(enhancementScript, page.context);
  const capture = page.navigator.mediaDevices.getUserMedia({ video: true });
  const rejected = assert.rejects(capture, { name: "AbortError" });
  await flush();
  page.windowListeners.get("pagehide")();
  page.windowListeners.get("pageshow")();
  finishCapture(page.stream);
  await rejected;
  assert.equal(page.track.readyState, "ended");
  assert.equal(zoomControl(page), null);
});

test("SPA navigation cancels an unreturned temporary stream without requiring pagehide", async () => {
  const page = createPage({ origin: "https://c-mobile.xmu.edu.cn", pathName: "/scanner" });
  let finishEnumeration;
  let enumerations = 0;
  page.navigator.mediaDevices.enumerateDevices = () => ++enumerations === 1 ? Promise.resolve([]) : new Promise((resolve) => { finishEnumeration = resolve; });
  vm.runInContext(enhancementScript, page.context);
  const capture = page.navigator.mediaDevices.getUserMedia({ video: true });
  const rejected = assert.rejects(capture, { name: "AbortError" });
  await flush();
  page.window.location.pathname = "/";
  scan(page);
  assert.equal(page.track.readyState, "ended");
  finishEnumeration(mainCameraDevices());
  await rejected;
  assert.equal(page.requested.length, 1);
  assert.equal(zoomControl(page), null);
});
