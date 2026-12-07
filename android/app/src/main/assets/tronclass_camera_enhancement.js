(() => {
  const TRUSTED_ORIGINS = new Set(["https://lnt.xmu.edu.cn", "https://c-mobile.xmu.edu.cn"]);
  const PATCH_KEY = "__xmuCameraEnhancementInstalled";
  const ZOOM_CONTROL_ID = "__xmuCameraZoomControl";
  const ZOOM_CONTROLLER_KEY = "__xmuCameraZoomController";
  const TARGET_WIDTH = 1920;
  const TARGET_HEIGHT = 1080;
  const MIN_WIDTH = 1280;
  const MIN_HEIGHT = 720;
  const SOFTWARE_MAX_ZOOM = 4;
  const DIAGNOSTICS_ENABLED = window.__XMU_CAMERA_DIAGNOSTICS__ === true;
  const DIAGNOSTICS_PREFIX = "[XMU_CAMERA_DIAG]";

  function diagnose(event, details) {
    if (!DIAGNOSTICS_ENABLED || !window.console || typeof window.console.info !== "function") return;
    try {
      window.console.info(`${DIAGNOSTICS_PREFIX} ${JSON.stringify({ event, ...details })}`);
    } catch (_) {}
  }

  function summarizeConstraint(value) {
    if (typeof value === "number" || typeof value === "string") return value;
    if (!value || typeof value !== "object" || Array.isArray(value)) return null;
    const result = {};
    ["exact", "ideal", "min", "max"].forEach((key) => {
      if (typeof value[key] === "number" || typeof value[key] === "string") result[key] = value[key];
    });
    return Object.keys(result).length > 0 ? result : null;
  }

  function summarizeVideoConstraints(constraints) {
    const video = constraints && constraints.video;
    if (video === false || video == null) return { enabled: false };
    if (video === true) return { enabled: true };
    if (typeof video !== "object" || Array.isArray(video)) return { enabled: Boolean(video) };
    return {
      enabled: true,
      width: summarizeConstraint(video.width),
      height: summarizeConstraint(video.height),
      facingMode: summarizeConstraint(video.facingMode),
      zoom: summarizeConstraint(video.zoom),
    };
  }

  function summarizeRange(range) {
    if (!range || typeof range !== "object") return null;
    const result = {};
    ["min", "max", "step"].forEach((key) => {
      if (Number.isFinite(range[key])) result[key] = range[key];
    });
    return Object.keys(result).length > 0 ? result : null;
  }

  function trackSnapshot(track) {
    let settings = {};
    let capabilities = {};
    try {
      if (typeof track.getSettings === "function") settings = track.getSettings() || {};
    } catch (_) {}
    try {
      if (typeof track.getCapabilities === "function") capabilities = track.getCapabilities() || {};
    } catch (_) {}
    return {
      kind: track.kind,
      readyState: track.readyState,
      settings: {
        width: settings.width,
        height: settings.height,
        frameRate: settings.frameRate,
        facingMode: settings.facingMode,
        zoom: settings.zoom,
      },
      capabilities: {
        width: summarizeRange(capabilities.width),
        height: summarizeRange(capabilities.height),
        zoom: summarizeRange(capabilities.zoom),
        focusMode: Array.isArray(capabilities.focusMode) ? capabilities.focusMode : null,
      },
    };
  }

  function summarizeCameraError(error) {
    return {
      name: error && error.name ? error.name : "unknown",
      constraint: error && typeof error.constraint === "string" ? error.constraint : null,
    };
  }

  const location = window.location;
  if (!location || !TRUSTED_ORIGINS.has(location.origin) || `${location.pathname}${location.hash || ""}`.toLowerCase().includes("/login")) return;
  if (window[PATCH_KEY]) return;
  window[PATCH_KEY] = true;
  let pageActive = true;
  let captureEpoch = 0;
  let captureRoute = cameraPageRoute();
  const pendingStreams = new Set();
  const preparedTracks = new WeakMap();

  function minimumOf(value, fallback) {
    const number = Number(value);
    return Number.isFinite(number) ? number : fallback;
  }

  function preferHighResolution(value, target, minimum, required) {
    if (value != null && typeof value !== "number" && (typeof value !== "object" || Array.isArray(value))) return value;
    const original = value && typeof value === "object" ? value : {};
    const ideal = Math.max(target, minimumOf(value, 0), minimumOf(original.exact, 0), minimumOf(original.ideal, 0), minimumOf(original.min, 0));
    // A page's VGA exact/max is a requested capture size, not a device limit.
    // Relax both together; keeping max:640 beside min:1280 is impossible.
    if (!required) return { ideal };
    const result = { min: Math.max(minimum, minimumOf(original.min, 0)), ideal };
    if (Number.isFinite(original.max)) result.max = Math.max(original.max, ideal, result.min);
    return result;
  }

  function improveConstraints(constraints, required = true) {
    if (!constraints || constraints.video == null || constraints.video === false) return constraints;
    const video = constraints.video === true ? {} : constraints.video;
    if (!video || typeof video !== "object" || Array.isArray(video)) return constraints;

    const improvedVideo = {
      ...video,
      width: preferHighResolution(video.width, TARGET_WIDTH, MIN_WIDTH, required),
      height: preferHighResolution(video.height, TARGET_HEIGHT, MIN_HEIGHT, required),
    };
    if (!("facingMode" in improvedVideo)) improvedVideo.facingMode = { ideal: "environment" };
    return { ...constraints, video: improvedVideo };
  }

  function isConstraintError(error) {
    return Boolean(error && ["OverconstrainedError", "ConstraintNotSatisfiedError"].includes(error.name));
  }

  async function applyPreferredTrackSettings(track) {
    if (typeof track.applyConstraints !== "function" || track.readyState !== "live") return;
    try {
      const current = typeof track.getConstraints === "function" ? track.getConstraints() : {};
      const improved = improveConstraints({ video: current });
      const video = improved && improved.video;
      if (!video) return;

      const capabilities = typeof track.getCapabilities === "function" ? track.getCapabilities() : null;
      const focusModes = capabilities && capabilities.focusMode;
      const advanced = Array.isArray(video.advanced) ? [...video.advanced] : [];
      const hasFocusMode = "focusMode" in video || advanced.some((constraint) => "focusMode" in constraint);
      if (!hasFocusMode && Array.isArray(focusModes) && focusModes.includes("continuous")) {
        advanced.push({ focusMode: "continuous" });
      }
      if (advanced.length > 0) video.advanced = advanced;
      diagnose("track_constraints_requested", { video: summarizeVideoConstraints({ video }) });
      try {
        await track.applyConstraints(video);
      } catch (error) {
        if (!isConstraintError(error) || track.readyState !== "live" || !pageActive) throw error;
        // An older camera may not provide 720p. Ask for its nearest supported
        // size instead of locking the stream back to the site's low exact size.
        await track.applyConstraints(improveConstraints({ video }, false).video);
      }
      if (DIAGNOSTICS_ENABLED) diagnose("track_constraints_applied", { track: trackSnapshot(track) });
    } catch (error) {
      if (DIAGNOSTICS_ENABLED) diagnose("track_constraints_failed", { error: summarizeCameraError(error) });
    }
  }

  function validZoomRange(value) {
    return value && Number.isFinite(value.min) && Number.isFinite(value.max) && value.max > value.min;
  }

  function videosForStream(stream) {
    const trackIds = new Set(stream.getVideoTracks().map((track) => track.id));
    return Array.from(document.querySelectorAll("video")).filter((video) => {
      const source = video.srcObject;
      if (source === stream) return true;
      if (!source || typeof source.getVideoTracks !== "function") return false;
      return source.getVideoTracks().some((track) => trackIds.has(track.id));
    });
  }

  function readSettings(track) {
    try {
      return typeof track.getSettings === "function" ? track.getSettings() || {} : {};
    } catch (_) {
      return {};
    }
  }

  function installZoomControl(track, stream, prepared) {
    let capabilities = null;
    let settings = null;
    try {
      capabilities = typeof track.getCapabilities === "function" ? track.getCapabilities() : null;
      settings = typeof track.getSettings === "function" ? track.getSettings() : null;
    } catch (_) {}

    const hardwareRange = capabilities && capabilities.zoom;
    let hardwareZoom = typeof track.applyConstraints === "function" && validZoomRange(hardwareRange) && Number.isFinite(settings && settings.zoom);
    let currentZoom = hardwareZoom
      ? Math.min(hardwareRange.max, Math.max(hardwareRange.min, settings.zoom))
      : 1;

    if (DIAGNOSTICS_ENABLED) {
      diagnose("zoom_control_ready", {
        mode: hardwareZoom ? "hardware" : "digital",
        zoomRange: summarizeRange(hardwareRange),
        matchedVideos: videosForStream(stream).length,
        track: trackSnapshot(track),
      });
    }

    const previousController = window[ZOOM_CONTROLLER_KEY];
    if (previousController && typeof previousController.cleanup === "function") previousController.cleanup();
    const previousControl = document.getElementById(ZOOM_CONTROL_ID);
    if (previousControl) previousControl.remove();

    const control = document.createElement("div");
    control.id = ZOOM_CONTROL_ID;
    control.setAttribute("role", "group");
    control.setAttribute("aria-label", "扫码相机缩放控制");
    control.style.cssText = [
      "position:fixed",
      "top:calc(env(safe-area-inset-top, 0px) + 12px)",
      "right:12px",
      "z-index:2147483647",
      "display:flex",
      "flex-direction:column",
      "gap:4px",
      "width:248px",
      "max-width:calc(100vw - 24px)",
      "box-sizing:border-box",
      "padding:8px 10px",
      "border-radius:14px",
      "background:rgba(0,0,0,.78)",
      "color:#fff",
      "font:14px/1.2 sans-serif",
      "box-shadow:0 2px 8px rgba(0,0,0,.35)",
      "touch-action:manipulation",
    ].join(";");

    const row = document.createElement("div");
    row.style.cssText = "display:flex;align-items:center;gap:7px";
    const title = document.createElement("span");
    title.textContent = "缩放";
    const slider = document.createElement("input");
    slider.type = "range";
    slider.min = String(hardwareZoom ? hardwareRange.min : 1);
    slider.max = String(hardwareZoom ? hardwareRange.max : SOFTWARE_MAX_ZOOM);
    slider.step = String(hardwareZoom && Number.isFinite(hardwareRange.step) && hardwareRange.step > 0 ? hardwareRange.step : 0.1);
    slider.value = String(currentZoom);
    slider.setAttribute("aria-label", "扫码画面缩放比例");
    slider.style.cssText = "flex:1;min-width:70px;margin:0;accent-color:#fff";

    const value = document.createElement("output");
    value.style.cssText = "min-width:38px;text-align:right";

    function makeButton(label, ariaLabel) {
      const button = document.createElement("button");
      button.type = "button";
      button.textContent = label;
      button.setAttribute("aria-label", ariaLabel);
      button.style.cssText = "width:30px;height:30px;padding:0;border:0;border-radius:50%;background:#fff;color:#111;font:bold 20px sans-serif";
      return button;
    }

    const minus = makeButton("−", "缩小扫码画面");
    const plus = makeButton("+", "放大扫码画面");
    row.append(title, minus, slider, plus, value);

    const status = document.createElement("small");
    status.style.cssText = "opacity:.9;font:12px/1.2 sans-serif";

    let waitingForVideo = false;
    function updateLabels() {
      value.textContent = `${currentZoom.toFixed(1)}×`;
      const actual = readSettings(track);
      const resolution = actual && actual.width && actual.height ? `${actual.width}×${actual.height}` : "分辨率检测中";
      status.textContent = `${hardwareZoom ? "相机变焦" : "数字缩放"} · ${waitingForVideo ? "等待相机画面" : resolution}`;
    }

    function clampZoom(zoom) {
      const minimum = hardwareZoom ? hardwareRange.min : 1;
      const maximum = hardwareZoom ? hardwareRange.max : SOFTWARE_MAX_ZOOM;
      return Math.min(maximum, Math.max(minimum, zoom));
    }

    const videoStyles = new Map();
    let desiredZoom = currentZoom;
    let applying = false;
    let reportedVideoBinding = false;
    let removed = false;
    let requestVersion = 0;
    let appliedVersion = 0;
    let seenVideo = videosForStream(stream).length > 0;
    const alive = () => !removed && pageActive && track.readyState === "live";

    function applyDigitalZoom(zoom) {
      const videos = videosForStream(stream);
      if (DIAGNOSTICS_ENABLED && !reportedVideoBinding && videos.length > 0) {
        diagnose("digital_zoom_video_bound", { videoCount: videos.length });
        reportedVideoBinding = true;
      }
      videos.forEach((video) => {
        if (zoom === 1) {
          const original = videoStyles.get(video);
          if (original) {
            video.style.transform = original.transform;
            video.style.transformOrigin = original.transformOrigin;
            videoStyles.delete(video);
          }
          return;
        }
        if (!videoStyles.has(video)) {
          videoStyles.set(video, {
            transform: video.style.transform,
            transformOrigin: video.style.transformOrigin,
          });
        }
        const original = videoStyles.get(video);
        const baseTransform = original.transform && original.transform !== "none" ? `${original.transform} ` : "";
        video.style.transform = `${baseTransform}scale(${zoom})`;
        video.style.transformOrigin = "center center";
      });
      waitingForVideo = videos.length === 0;
      if (videos.length > 0) seenVideo = true;
      return videos.length > 0;
    }

    function restoreVideoStyles() {
      videoStyles.forEach((original, video) => {
        video.style.transform = original.transform;
        video.style.transformOrigin = original.transformOrigin;
      });
      videoStyles.clear();
    }

    function readBackOrSwitchToDigitalZoom() {
      const actual = readSettings(track).zoom;
      if (Number.isFinite(actual)) currentZoom = actual;
      // CSS scaling compounds any zoom still applied by the camera. Only use
      // the digital fallback after the camera confirms its baseline; otherwise
      // keep the real readback and let a later request try the hardware again.
      if (!Number.isFinite(actual) || Math.abs(actual - 1) > 0.001) return;
      hardwareZoom = false;
      currentZoom = 1;
      slider.min = "1";
      slider.max = String(SOFTWARE_MAX_ZOOM);
      slider.step = "0.1";
    }

    const applyZoom = async () => {
      if (applying || !alive()) return;
      applying = true;
      try {
        // Resolution/focus and user zoom must not apply competing constraints.
        await prepared;
        while (alive() && appliedVersion !== requestVersion) {
          const version = requestVersion;
          const nextZoom = clampZoom(desiredZoom);
          if (hardwareZoom) {
            const before = readSettings(track).zoom;
            try {
              const current = typeof track.getConstraints === "function" ? track.getConstraints() : {};
              const advanced = Array.isArray(current.advanced)
                ? current.advanced.filter((constraint) => !("zoom" in constraint))
                : [];
              advanced.push({ zoom: nextZoom });
              await track.applyConstraints({ ...current, zoom: nextZoom, advanced });
            } catch (_) {
              if (!alive()) return;
              readBackOrSwitchToDigitalZoom();
            }
            if (!alive()) return;
            if (hardwareZoom) {
              const actual = readSettings(track).zoom;
              if (!Number.isFinite(actual) || (Math.abs(actual - before) < 0.001 && Math.abs(nextZoom - before) > 0.001)) {
                // Some WebViews resolve applyConstraints while ignoring zoom.
                // Use visible digital scaling instead of claiming success.
                readBackOrSwitchToDigitalZoom();
              } else {
                currentZoom = actual;
              }
            }
          }
          if (!hardwareZoom) {
            const digitalZoom = clampZoom(nextZoom);
            if (applyDigitalZoom(digitalZoom)) currentZoom = digitalZoom;
          }
          appliedVersion = version;
          if (requestVersion === version) {
            desiredZoom = waitingForVideo ? clampZoom(nextZoom) : currentZoom;
            slider.value = String(desiredZoom);
          }
          updateLabels();
          if (DIAGNOSTICS_ENABLED) {
            diagnose("zoom_applied", { mode: hardwareZoom ? "hardware" : "digital", zoom: currentZoom, track: trackSnapshot(track) });
          }
        }
      } finally {
        applying = false;
      }
    };

    function setZoom(nextZoom) {
      if (!alive() || !Number.isFinite(nextZoom)) return;
      desiredZoom = clampZoom(nextZoom);
      requestVersion += 1;
      slider.value = String(desiredZoom);
      void applyZoom();
    }

    slider.addEventListener("input", () => setZoom(Number(slider.value)));
    minus.addEventListener("click", () => setZoom(Number(slider.value) - (hardwareZoom && hardwareRange.step > 0 ? hardwareRange.step : 0.2)));
    plus.addEventListener("click", () => setZoom(Number(slider.value) + (hardwareZoom && hardwareRange.step > 0 ? hardwareRange.step : 0.2)));
    ["pointerdown", "touchstart", "click"].forEach((eventName) => {
      control.addEventListener(eventName, (event) => event.stopPropagation(), { passive: true });
    });

    control.append(row, status);
    (document.body || document.documentElement).append(control);
    updateLabels();

    const cleanup = () => {
      if (removed) return;
      removed = true;
      restoreVideoStyles();
      control.remove();
      if (typeof track.removeEventListener === "function") track.removeEventListener("ended", cleanup);
      const controller = window[ZOOM_CONTROLLER_KEY];
      if (controller && controller.cleanup === cleanup) window[ZOOM_CONTROLLER_KEY] = null;
    };
    const refresh = () => {
      const videos = videosForStream(stream);
      if (!alive() || !control.isConnected || (seenVideo && videos.length === 0)) {
        cleanup();
        return false;
      }
      if (videos.length > 0) seenVideo = true;
      if (!applying) {
        if (hardwareZoom) {
          const actual = readSettings(track).zoom;
          if (Number.isFinite(actual)) {
            currentZoom = actual;
            desiredZoom = actual;
            slider.value = String(actual);
          }
        } else if (applyDigitalZoom(desiredZoom)) {
          currentZoom = desiredZoom;
        }
        updateLabels();
      }
      return true;
    };
    window[ZOOM_CONTROLLER_KEY] = { track, stream, cleanup, refresh };
    if (typeof track.addEventListener === "function") track.addEventListener("ended", cleanup, { once: true });
  }

  function configureStream(stream) {
    if (!pageActive || !stream || typeof stream.getVideoTracks !== "function") return stream;
    const track = stream.getVideoTracks().find((candidate) => candidate.readyState === "live");
    if (!track) return stream;
    const current = window[ZOOM_CONTROLLER_KEY];
    if (current && current.track === track) return stream;
    if (!preparedTracks.has(track)) preparedTracks.set(track, applyPreferredTrackSettings(track));
    if (document.body || document.documentElement) installZoomControl(track, stream, preparedTracks.get(track));
    return stream;
  }

  // Covers a stream started before fallback injection, a saved native entry,
  // and videos added or assigned srcObject after getUserMedia has returned.
  // One page-scoped observer is stopped on pagehide and resumed for bfcache.
  let scanTimer = null;
  function scanVideos() {
    if (!pageActive) return;
    syncCaptureRoute();
    const current = window[ZOOM_CONTROLLER_KEY];
    if (current && current.refresh()) return;
    for (const video of document.querySelectorAll("video")) {
      const stream = video.srcObject;
      if (stream && typeof stream.getVideoTracks === "function" && stream.getVideoTracks().some((track) => track.readyState === "live")) {
        configureStream(stream);
        break;
      }
    }
  }
  function resumeObservation() {
    pageActive = true;
    if (scanTimer === null) scanTimer = window.setInterval(scanVideos, 500);
    scanVideos();
  }
  window.addEventListener("pagehide", () => {
    pageActive = false;
    cancelPendingCaptures();
    if (scanTimer !== null) window.clearInterval(scanTimer);
    scanTimer = null;
    const current = window[ZOOM_CONTROLLER_KEY];
    if (current) current.cleanup();
  });
  window.addEventListener("pageshow", resumeObservation);
  document.addEventListener("loadedmetadata", scanVideos, true);
  document.addEventListener("playing", scanVideos, true);

  function stopPendingStream(stream) {
    pendingStreams.delete(stream);
    const tracks = typeof stream.getTracks === "function" ? stream.getTracks() : stream.getVideoTracks();
    tracks.forEach((track) => { if (typeof track.stop === "function") track.stop(); });
  }

  function cameraPageRoute() {
    return `${location.pathname}${location.search || ""}${location.hash || ""}`;
  }

  function cancelPendingCaptures() {
    captureEpoch += 1;
    for (const stream of pendingStreams) stopPendingStream(stream);
  }

  function syncCaptureRoute() {
    const route = cameraPageRoute();
    if (route !== captureRoute) {
      captureRoute = route;
      cancelPendingCaptures();
    }
  }

  function checkCaptureActive(epoch) {
    syncCaptureRoute();
    if (pageActive && epoch === captureEpoch) return;
    const error = new Error("Camera request cancelled because the page was left");
    error.name = "AbortError";
    throw error;
  }

  function canChooseMainCamera(constraints) {
    const video = constraints && constraints.video;
    if (video === true) return true;
    if (!video || typeof video !== "object" || Array.isArray(video)) return false;
    if ("deviceId" in video) return false;
    if (Array.isArray(video.advanced) && video.advanced.some((item) => "deviceId" in item || "facingMode" in item)) return false;
    const facing = video.facingMode;
    if (facing == null) return true;
    if (facing === "environment") return true;
    // Keep any explicit front/side-camera preference, including ideal and arrays.
    if (typeof facing !== "object" || Array.isArray(facing)) return false;
    const values = [facing.exact, facing.ideal].filter((value) => value != null);
    return values.length > 0 && values.every((value) => value === "environment");
  }

  async function preferredMainCamera(epoch) {
    checkCaptureActive(epoch);
    const devices = navigator.mediaDevices;
    if (!devices || typeof devices.enumerateDevices !== "function") return null;
    let list;
    try {
      list = await devices.enumerateDevices();
    } catch (_) {
      checkCaptureActive(epoch);
      return null;
    }
    checkCaptureActive(epoch);
    // Chromium's Android Camera2 label identifies camera 0 independently of
    // enumerateDevices ordering (some phones list a close-focus-poor tele first).
    const main = list.find((device) => device.kind === "videoinput" &&
      /^camera(?:2)?\s+0\s*,\s*facing\s+back\b/i.test(device.label || "") && device.deviceId);
    return main ? main.deviceId : null;
  }

  function withMainCamera(constraints, mainCamera) {
    return { ...constraints, video: { ...(constraints.video === true ? {} : constraints.video), deviceId: { exact: mainCamera } } };
  }

  function isSelectionError(error) {
    return isConstraintError(error) || Boolean(error && ["NotFoundError", "DevicesNotFoundError", "NotReadableError", "TrackStartError", "AbortError"].includes(error.name));
  }

  async function acquireStream(original, constraints, prefix, epoch) {
    const improved = improveConstraints(constraints);
    const attempts = improved === constraints ? [constraints] : [improved, improveConstraints(constraints, false), constraints];
    if (DIAGNOSTICS_ENABLED) diagnose(`${prefix}_request`, {
      original: summarizeVideoConstraints(constraints),
      enhanced: summarizeVideoConstraints(improved),
    });
    for (let index = 0; index < attempts.length; index += 1) {
      try {
        checkCaptureActive(epoch);
        const stream = await original(attempts[index]);
        pendingStreams.add(stream);
        try {
          checkCaptureActive(epoch);
        } catch (error) {
          stopPendingStream(stream);
          throw error;
        }
        return stream;
      } catch (error) {
        if (!isConstraintError(error) || index === attempts.length - 1) {
          if (DIAGNOSTICS_ENABLED) diagnose(`${prefix}_failure`, { error: summarizeCameraError(error) });
          throw error;
        }
        if (DIAGNOSTICS_ENABLED) diagnose(`${prefix}_retry`, {
          error: summarizeCameraError(error),
          video: summarizeVideoConstraints(attempts[index + 1]),
        });
      }
    }
  }

  async function requestStream(original, constraints, prefix) {
    syncCaptureRoute();
    const epoch = captureEpoch;
    let stream = null;
    try {
      const autoSelect = canChooseMainCamera(constraints);
      let mainCamera = autoSelect ? await preferredMainCamera(epoch) : null;
      if (mainCamera) {
        try {
          stream = await acquireStream(original, withMainCamera(constraints, mainCamera), prefix, epoch);
          diagnose("main_camera_selected", { stage: "before_capture" });
        } catch (error) {
          checkCaptureActive(epoch);
          if (!isSelectionError(error)) throw error;
          diagnose("main_camera_unavailable", { error: summarizeCameraError(error) });
          stream = await acquireStream(original, constraints, prefix, epoch);
        }
      } else {
        stream = await acquireStream(original, constraints, prefix, epoch);
        // Labels can be blank until the first camera permission is granted.
        mainCamera = autoSelect ? await preferredMainCamera(epoch) : null;
        if (mainCamera && stream.getVideoTracks().some((track) => readSettings(track).deviceId !== mainCamera)) {
          // Release the temporary camera first: concurrent rear lenses are not
          // supported on every phone. The page has not received this stream yet.
          stopPendingStream(stream);
          stream = null;
          try {
            stream = await acquireStream(original, withMainCamera(constraints, mainCamera), prefix, epoch);
            diagnose("main_camera_selected", { stage: "after_permission" });
          } catch (error) {
            checkCaptureActive(epoch);
            if (!isSelectionError(error)) throw error;
            diagnose("main_camera_unavailable", { error: summarizeCameraError(error) });
            stream = await acquireStream(original, constraints, prefix, epoch);
          }
        }
      }
      checkCaptureActive(epoch);
      if (DIAGNOSTICS_ENABLED) diagnose(`${prefix}_success`, { tracks: stream.getVideoTracks().map(trackSnapshot) });
      configureStream(stream);
      pendingStreams.delete(stream);
      return stream;
    } catch (error) {
      if (stream && pendingStreams.has(stream)) stopPendingStream(stream);
      throw error;
    }
  }

  const mediaDevices = navigator.mediaDevices;
  if (DIAGNOSTICS_ENABLED) {
    diagnose("script_installed", {
      origin: location.origin,
      mediaDevicesAvailable: Boolean(mediaDevices),
      getUserMediaAvailable: Boolean(mediaDevices && typeof mediaDevices.getUserMedia === "function"),
    });
  }
  if (mediaDevices && typeof mediaDevices.getUserMedia === "function") {
    const originalGetUserMedia = mediaDevices.getUserMedia.bind(mediaDevices);
    try {
      mediaDevices.getUserMedia = (constraints) => requestStream(originalGetUserMedia, constraints, "get_user_media");
    } catch (error) {
      if (DIAGNOSTICS_ENABLED) diagnose("get_user_media_patch_failed", { error: summarizeCameraError(error) });
    }
  }

  const legacyEntries = ["getUserMedia", "webkitGetUserMedia"]
    .map((name) => [name, navigator[name]])
    .filter(([, original]) => typeof original === "function");
  for (const [name, original] of legacyEntries) {
    try {
      navigator[name] = (constraints, onSuccess, onError) => {
        const request = (next) => new Promise((resolve, reject) => original.call(navigator, next, resolve, reject));
        requestStream(request, constraints, "legacy_get_user_media").then(onSuccess, onError);
      };
    } catch (error) {
      if (DIAGNOSTICS_ENABLED) diagnose("legacy_get_user_media_patch_failed", { error: summarizeCameraError(error) });
    }
  }
  if (!navigator.getUserMedia && typeof navigator.webkitGetUserMedia === "function") navigator.getUserMedia = navigator.webkitGetUserMedia;
  resumeObservation();
})();
