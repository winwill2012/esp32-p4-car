// A WebView cannot capture other apps' audio or the system screen. Composite
// the two live feeds locally and include only the visible driving controls.
const $ = selector => document.querySelector(selector);
const FPS = 24;
const MAX_BYTES = 96 * 1024 * 1024;
const stopTracks = stream => stream?.getTracks().forEach(track => track.stop());
const pad = value => String(value).padStart(2, '0');

function drawFeed(ctx, video, bounds, cover) {
  if (video.hidden || video.readyState < 2 || !video.videoWidth) return false;
  const { left, top, width, height } = bounds;
  const scale = (cover ? Math.max : Math.min)(width / video.videoWidth, height / video.videoHeight);
  const w = video.videoWidth * scale, h = video.videoHeight * scale;
  ctx.save();
  ctx.beginPath();
  ctx.rect(left, top, width, height);
  ctx.clip();
  ctx.translate(left + width / 2, top + height / 2);
  ctx.scale(video.hasAttribute('data-flip-x') ? -1 : 1, video.hasAttribute('data-flip-y') ? -1 : 1);
  ctx.drawImage(video, -w / 2, -h / 2, w, h);
  ctx.restore();
  return true;
}

function pill(ctx, rect, color, radius) {
  const { left: x, top: y, width: w, height: h } = rect;
  const r = Math.min(radius, w / 2, h / 2);
  ctx.beginPath();
  ctx.moveTo(x + r, y);
  ctx.arcTo(x + w, y, x + w, y + h, r);
  ctx.arcTo(x + w, y + h, x, y + h, r);
  ctx.arcTo(x, y + h, x, y, r);
  ctx.arcTo(x, y, x + w, y, r);
  ctx.closePath();
  ctx.fillStyle = color;
  ctx.fill();
}

function drawStick(ctx, stick) {
  const track = stick.getBoundingClientRect();
  const thumb = stick.querySelector('.steering-knob')?.getBoundingClientRect();
  const style = getComputedStyle(stick);
  if (!track.width || !thumb?.width || style.visibility === 'hidden') return;
  ctx.save();
  ctx.globalAlpha = Number(style.opacity);
  const vertical = track.height > track.width;
  const accent = style.getPropertyValue('--accent');
  pill(ctx, track, style.backgroundColor, Math.min(track.width, track.height) * 0.234);
  ctx.strokeStyle = 'rgba(' + accent + ',.42)';
  ctx.lineWidth = 1.4;
  ctx.stroke();
  ctx.save();
  ctx.translate(track.left + track.width / 2, track.top + track.height / 2);
  if (vertical) ctx.rotate(-Math.PI / 2);
  const unit = Math.max(track.width, track.height) / 330;
  ctx.scale(unit, unit);
  ctx.lineCap = 'round';
  ctx.lineWidth = 9.5;
  ctx.strokeStyle = style.getPropertyValue('--rail');
  ctx.beginPath();
  ctx.moveTo(-114, 0);
  ctx.lineTo(114, 0);
  ctx.stroke();
  ctx.lineWidth = 3.1;
  ctx.strokeStyle = style.getPropertyValue('--ticks');
  ctx.beginPath();
  for (const x of [-76, -38, 0, 38, 76]) {
    ctx.moveTo(x, x ? -16 : -27);
    ctx.lineTo(x, x ? 16 : 27);
  }
  ctx.stroke();
  ctx.lineWidth = 4.8;
  ctx.strokeStyle = 'rgba(' + accent + ',.65)';
  for (const side of [-1, 1]) {
    ctx.beginPath();
    ctx.moveTo(side * 134, -10.8);
    ctx.lineTo(side * 148, 0);
    ctx.lineTo(side * 134, 10.8);
    ctx.stroke();
  }
  ctx.restore();
  ctx.translate(thumb.left + thumb.width / 2, thumb.top + thumb.height / 2);
  const radius = thumb.width / 2;
  const gradient = ctx.createRadialGradient(-radius * .3, -radius * .36, 0, 0, 0, radius);
  gradient.addColorStop(0, 'rgba(' + accent + ',.8)');
  gradient.addColorStop(.8, '#224447b5');
  gradient.addColorStop(1, '#0c1c23db');
  ctx.beginPath();
  ctx.arc(0, 0, radius, 0, Math.PI * 2);
  ctx.fillStyle = gradient;
  ctx.fill();
  ctx.strokeStyle = style.getPropertyValue('--ring');
  ctx.stroke();
  if (vertical) ctx.rotate(Math.PI / 2);
  ctx.fillStyle = style.getPropertyValue('--grip');
  for (const x of [-5, 0, 5]) ctx.fillRect(x - .75, -radius * .32, 1.5, radius * .64);
  ctx.restore();
}

// Use the same SVGs and short/long labels as the controls on screen. Paths are
// static, while position, enabled state, and the active label can change.
function controlPainter(element) {
  const icons = window.Path2D ? Array.from(element.querySelectorAll('svg.button-icon'), svg => ({
    svg, path: new Path2D(svg.querySelector('path').getAttribute('d')),
  })) : [];
  const labels = element.querySelectorAll('.button-label, .short-label');
  return ctx => drawControl(ctx, element, icons, labels);
}

function drawControl(ctx, element, icons, labels) {
  const rect = element.getBoundingClientRect();
  if (!rect.width || !rect.height) return;
  const style = getComputedStyle(element);
  if (style.visibility === 'hidden') return;
  ctx.save();
  ctx.globalAlpha = Number(style.opacity);
  pill(ctx, rect, style.backgroundColor, parseFloat(style.borderRadius) || 10);
  ctx.fillStyle = style.color;
  ctx.font = style.fontWeight + ' ' + style.fontSize + ' sans-serif';
  if (icons.length) {
    for (const { svg, path } of icons) {
      const box = svg.getBoundingClientRect();
      if (!box.width) continue;
      ctx.save();
      ctx.translate(box.left, box.top);
      ctx.scale(box.width / 24, box.height / 24);
      ctx.lineCap = ctx.lineJoin = 'round';
      ctx.lineWidth = 2;
      ctx.strokeStyle = style.color;
      ctx.stroke(path);
      ctx.restore();
    }
  }
  if (icons.length && labels.length) {
    for (const label of labels) {
      const box = label.getBoundingClientRect();
      if (box.width) ctx.fillText(label.textContent.trim(), box.left + box.width / 2, box.top + box.height / 2);
    }
  } else if (element.id !== 'tilt-panel') {
    ctx.fillText(element.innerText.trim() || element.getAttribute('aria-label') || '',
      rect.left + rect.width / 2, rect.top + rect.height / 2, rect.width - 6);
  }
  ctx.restore();
}

function compositor(phone, car) {
  const root = $('#drive-view');
  const panel = $('#phone-panel');
  const screen = $('.screen');
  const controls = Array.from(root.querySelectorAll(
    '#phone-badge, #car-badge, #headlight, #video-quality > summary, #environment, #help, ' +
    '#tilt-panel, #tilt-value, #recenter, #audio, #mic, #communication'
  ), controlPainter);
  const sticks = root.querySelectorAll('#throttle, #steering');
  const { width, height } = root.getBoundingClientRect();
  if (!width || !height || !panel.getBoundingClientRect().height) throw new Error('Missing recording layout');
  const scale = Math.min(720 / width, 1600 / height);
  const canvas = document.createElement('canvas');
  canvas.width = 2 * Math.floor(width * scale / 2);
  canvas.height = 2 * Math.floor(height * scale / 2);
  const ctx = canvas.getContext('2d', { alpha: false });
  ctx.textAlign = 'center';
  ctx.textBaseline = 'middle';
  const draw = () => {
    const view = root.getBoundingClientRect();
    const sx = canvas.width / view.width, sy = canvas.height / view.height;
    ctx.setTransform(sx, 0, 0, sy, -sx * view.left, -sy * view.top);
    ctx.fillStyle = '#f3f7f7';
    ctx.fillRect(view.left, view.top, view.width, view.height);
    const box = screen.getBoundingClientRect();
    ctx.fillStyle = '#102324';
    ctx.fillRect(view.left, view.top, view.width, box.bottom - view.top);
    drawFeed(ctx, phone, panel.getBoundingClientRect(), true);
    if (!drawFeed(ctx, car, box, false)) {
      ctx.font = '14px sans-serif';
      ctx.fillStyle = '#fff';
      ctx.fillText($('#placeholder').innerText || '等待小车画面', box.left + box.width / 2, box.top + box.height / 2, box.width - 32);
    }
    controls.forEach(paint => paint(ctx));
    sticks.forEach(stick => drawStick(ctx, stick));
  };
  draw();
  return { canvas, draw };
}

// Keep a single local result across WebView reloads. No footage is uploaded.
function localClip(action, clip) {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open('p4-recording', 1);
    open.onerror = () => reject(open.error);
    open.onupgradeneeded = () => open.result.createObjectStore('clips');
    open.onsuccess = () => {
      const db = open.result;
      try {
        const tx = db.transaction('clips', action === 'get' ? 'readonly' : 'readwrite');
        const store = tx.objectStore('clips');
        const request = action === 'put' ? store.put(clip, 'latest') : store[action]('latest');
        tx.oncomplete = () => resolve(request.result);
        tx.onabort = () => reject(tx.error);
      } catch (error) {
        reject(error);
      } finally {
        db.close();
      }
    };
  });
}

function resultViewer(notify) {
  const save = $('#record-save'), dialog = $('#record-result');
  const player = dialog.querySelector('video'), status = dialog.querySelector('p');
  const download = $('#record-download'), share = $('#record-share');
  let latest, url, persistent, disposed;
  function release() {
    if (!url) return;
    player.pause();
    player.removeAttribute('src');
    player.load();
    download.removeAttribute('href');
    share.onclick = null;
    URL.revokeObjectURL(url);
    url = null;
  }
  function close() {
    if (dialog.open && dialog.close) dialog.close();
    else dialog.removeAttribute('open');
    release();
  }
  dialog.addEventListener('close', release);
  player.onerror = () => {
    if (url) status.textContent = '此视频无法在当前页面播放，可尝试下载后用系统播放器打开。';
  };
  save.onclick = () => {
    if (!latest || url) return;
    url = URL.createObjectURL(latest.blob);
    player.src = download.href = url;
    download.download = latest.name;
    let files;
    share.hidden = true;
    try {
      files = [new File([latest.blob], latest.name, { type: latest.blob.type })];
      share.hidden = !(navigator.share && navigator.canShare?.({ files }));
    } catch { /* Preview and download also work without native file sharing. */ }
    share.onclick = async () => {
      try { await navigator.share({ files }); }
      catch (error) {
        if (error.name !== 'AbortError') status.textContent = '微信未能分享此文件，请尝试下载。';
      }
    };
    status.textContent = persistent ? '此设备只保留最近一段视频。请在下次录制前保存。'
      : '视频仅在当前页面可用，请在离开前保存。';
    download.onclick = () => {
      status.textContent = share.hidden ? '请检查下载列表。若微信限制下载，可在这里回看视频。'
        : '请检查下载列表。若微信限制下载，可尝试系统分享。';
    };
    if (dialog.showModal) dialog.showModal();
    else dialog.setAttribute('open', '');
  };
  $('#record-close').onclick = close;
  $('#record-delete').onclick = async () => {
    if (!window.confirm('删除此页面保存的录制视频？')) return;
    try { await localClip('delete'); }
    catch {
      if (persistent) {
        status.textContent = '删除失败，请重试。';
        return;
      }
    }
    latest = null;
    save.hidden = true;
    close();
  };
  localClip('get').then(clip => {
    if (!disposed && !latest && clip?.blob) {
      latest = clip;
      persistent = true;
      save.hidden = false;
    }
  }).catch(() => {});
  return {
    setBusy(busy) { save.disabled = busy; },
    async publish(blob, reason) {
      const extension = blob.type.startsWith('video/mp4') ? 'mp4' : 'webm';
      const clip = { blob, name: 'P4Car_' + Date.now() + '.' + extension };
      latest = clip;
      persistent = false;
      save.hidden = false;
      try {
        await localClip('put', clip);
        if (latest === clip) persistent = true;
      } catch { /* Private browsing and quota limits may prevent local caching. */ }
      if (!disposed && latest === clip) {
        const message = persistent ? '视频已保存在本机，点「查看视频」分享或下载。'
          : '本机缓存不可用，请在离开页面前点「查看视频」保存。';
        notify((reason || '') + message);
      }
    },
    close,
    dispose() {
      disposed = true;
      close();
      latest = null;
    },
  };
}

function recorderFor(stream) {
  const formats = ['video/mp4', 'video/webm;codecs=vp8,opus', 'video/webm'];
  const mimeType = formats.find(type => MediaRecorder.isTypeSupported?.(type));
  return new MediaRecorder(stream, { ...(mimeType && { mimeType }), videoBitsPerSecond: 3000000 });
}

// The mixed stream has its own audio track. Never stop the WebRTC receiver
// track, even if the user disconnects or changes video quality mid-recording.
function connectAudio(session, speaker) {
  const audio = session.audio;
  const mix = audio.createMediaStreamDestination();
  session.stream.addTrack(mix.stream.getAudioTracks()[0]);
  const input = audio.createGain();
  input.gain.value = session.mic && session.internal ? .5 : 1;
  input.connect(mix);
  if (session.mic) audio.createMediaStreamSource(session.mic).connect(input);
  if (!session.internal) return;
  let track, source;
  session.syncSound = () => {
    const current = !speaker.muted && !speaker.paused && speaker.srcObject?.getAudioTracks()[0];
    if (track === current) return;
    source?.disconnect();
    track = current;
    if (track) {
      source = audio.createMediaStreamSource(new MediaStream([track]));
      source.connect(input);
    }
  };
  session.syncSound();
}

export function createRecording({ enabled, recordMic, recordInternal, stopMic, onMicBusy, notify }) {
  if (!enabled) return { setVisible() {}, stop() {}, dispose() {}, usesMic: () => false };
  const phone = $('#phone-video'), car = $('#video'), speaker = $('#speaker');
  const cameraStatus = $('#phone-status'), toggle = $('#record-toggle'), clock = $('#record-clock');
  const switchCar = $('#switch-car');
  const viewer = resultViewer(notify);
  let visible = false, disposed = false, attempt = 0, session;

  function previewMessage(text) {
    cameraStatus.textContent = text;
    cameraStatus.hidden = !text;
  }

  function closeCamera() {
    ++attempt;
    cameraStatus.disabled = false;
    stopTracks(phone.srcObject);
    phone.srcObject = null;
  }

  async function preview() {
    if (!visible || disposed || cameraStatus.disabled) return;
    if (!navigator.mediaDevices?.getUserMedia) {
      previewMessage('当前环境无法打开相机，请使用支持相机权限的浏览器或 Android 版。');
      return;
    }
    closeCamera();
    const token = attempt;
    cameraStatus.disabled = true;
    previewMessage('正在打开手机摄像头…');
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: { ideal: 'environment' }, width: { ideal: 1280 }, height: { ideal: 720 } },
        audio: false,
      });
      if (attempt !== token) return stopTracks(stream);
      phone.muted = true;
      phone.srcObject = stream;
      stream.getVideoTracks()[0].onended = () => {
        if (token !== attempt) return;
        stop('手机摄像头已关闭。');
        closeCamera();
        previewMessage('手机摄像头已关闭，点按重新开启');
      };
      await phone.play();
      if (token === attempt) previewMessage('');
    } catch {
      if (token === attempt) {
        closeCamera();
        previewMessage('请允许使用相机后点按重试。若微信不支持，请使用 Android 版。');
      }
    } finally {
      if (token === attempt) cameraStatus.disabled = false;
    }
  }

  function release(s) {
    cancelAnimationFrame(s.frame);
    stopTracks(s.mic);
    stopTracks(s.stream);
    s.audio?.close().catch(() => {});
    if (s.micRequested) onMicBusy(false);
  }

  function finish(s) {
    if (session !== s) return;
    session = null;
    if (!s.stopping) release(s);
    viewer.setBusy(false);
    switchCar.hidden = false;
    toggle.disabled = false;
    toggle.setAttribute('aria-pressed', 'false');
    toggle.textContent = '开始录制';
    clock.hidden = true;
    if (s.bytes) {
      const type = (s.chunks[0].type || s.recorder.mimeType).split(';')[0];
      viewer.publish(new Blob(s.chunks, { type }), s.reason);
    } else if (s.recorder && !s.failed) {
      notify('录制时间太短，未生成视频。');
    }
  }

  function stop(reason) {
    const s = session;
    if (!s || s.stopping) return;
    s.stopping = true;
    if (typeof reason === 'string') {
      s.reason = reason;
      notify(reason);
    }
    toggle.disabled = true;
    toggle.textContent = '正在结束';
    if (s.recorder && s.recorder.state !== 'inactive') s.recorder.stop();
    release(s);
    // When a recorder has started, wait for the final dataavailable event.
    if (!s.started) finish(s);
  }

  function drawFrame(s, now) {
    if (s !== session || s.stopping) return;
    if (innerWidth > innerHeight) return stop('录制模式需要竖屏，已停止录制。');
    if (now >= s.nextDraw) {
      const interval = 1000 / FPS;
      s.nextDraw = now + interval - (now - s.nextDraw) % interval;
      try {
        s.syncSound?.();
        s.draw();
      } catch {
        stop('画面或音频中断，已停止录制。');
        return;
      }
      const seconds = Math.floor((now - s.startTime) / 1000);
      if (seconds !== s.seconds) {
        s.seconds = seconds;
        clock.textContent = pad(Math.floor(seconds / 60)) + ':' + pad(seconds % 60);
      }
    }
    s.frame = requestAnimationFrame(t => drawFrame(s, t));
  }

  async function start() {
    if (disposed || !visible || session) return;
    if (innerWidth > innerHeight) return notify('请将手机转为竖屏后再录制。');
    if (!window.MediaRecorder || !HTMLCanvasElement.prototype.captureStream) {
      return notify('当前微信或浏览器不支持双画面录制，请使用 Android 版。');
    }
    if (!phone.srcObject?.active || phone.readyState < 2) {
      if (!phone.srcObject) preview();
      return notify('请等待手机摄像头画面出现后再录制。');
    }
    const s = session = { chunks: [], bytes: 0, micRequested: recordMic, internal: recordInternal };
    viewer.setBusy(true);
    switchCar.hidden = true;
    toggle.disabled = true;
    toggle.textContent = '正在准备';
    let error = '无法启动录制，请使用支持视频录制的浏览器或 Android 版。';
    try {
      if (recordMic || recordInternal) {
        error = '当前环境无法录制声音，请关闭录音选项后重试。';
        s.audio = new (window.AudioContext || window.webkitAudioContext)();
        await s.audio.resume();
        if (s !== session) return;
      }
      if (recordMic) {
        error = '无法录制麦克风，请检查微信及系统的录音权限。';
        onMicBusy(true);
        await stopMic();
        if (s !== session) return;
        const mic = await navigator.mediaDevices.getUserMedia({
          audio: { echoCancellation: true, noiseSuppression: true, channelCount: 1 }, video: false,
        });
        if (s !== session) return stopTracks(mic);
        s.mic = mic;
        mic.getAudioTracks()[0].onended = () => {
          if (session === s) stop('麦克风不可用，已停止录制。');
        };
      }
      error = '无法合成双画面，请使用支持视频录制的浏览器或 Android 版。';
      const { canvas, draw } = compositor(phone, car);
      s.draw = draw;
      s.stream = canvas.captureStream(FPS);
      if (s.audio) connectAudio(s, speaker);
      s.recorder = recorderFor(s.stream);
      s.recorder.ondataavailable = ({ data }) => {
        if (!data.size) return;
        s.chunks.push(data);
        s.bytes += data.size;
        if (s.bytes >= MAX_BYTES && session === s) stop('单段视频达到本机缓存上限，已停止录制。');
      };
      s.recorder.onstop = () => finish(s);
      s.recorder.onerror = () => {
        s.failed = true;
        if (s === session) stop('录制意外中断，请检查已生成的片段。');
      };
      s.recorder.start(1000);
      s.started = true;
      s.startTime = performance.now();
      s.nextDraw = s.startTime;
      toggle.disabled = false;
      toggle.textContent = '停止录制';
      toggle.setAttribute('aria-pressed', 'true');
      clock.hidden = false;
      drawFrame(s, s.startTime);
      if (recordInternal && (speaker.muted || speaker.paused)) {
        notify('打开「声音」后才会录入小车声音，微信内无法录制其他应用音频。');
      }
    } catch {
      if (s !== session) return;
      s.failed = true;
      stop(error);
    }
  }

  function setVisible(value) {
    if (disposed || visible === value) return;
    visible = value;
    if (visible) preview();
    else {
      stop();
      closeCamera();
      viewer.close();
    }
  }
  toggle.onclick = () => session ? stop() : start();
  cameraStatus.onclick = preview;
  setVisible(!document.hidden);
  return {
    setVisible, stop,
    usesMic: () => Boolean(session?.micRequested && !session.stopping),
    dispose() {
      setVisible(false);
      disposed = true;
      toggle.onclick = cameraStatus.onclick = null;
      viewer.dispose();
    },
  };
}
