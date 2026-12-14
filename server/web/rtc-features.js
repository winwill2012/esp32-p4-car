const selectionKey = 'p4-selected-car-v1';
const validCar = car => typeof car?.id === 'string' && /^[a-z0-9][a-z0-9_-]{0,31}$/.test(car.id)
  && typeof car.name === 'string' && car.name.length > 0 && car.name.length <= 24;

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text) node.textContent = text;
  if (className) node.className = className;
  return node;
}

// Only the car video may be sent to the analysis service, even in dual view.
export async function snapshot(video) {
  if (!video.videoWidth || !video.videoHeight || video.readyState < 2) return;
  const canvas = element('canvas');
  for (const [width, quality] of [[1280, 0.86], [960, 0.72], [640, 0.65]]) {
    const ratio = Math.min(1, width / Math.max(video.videoWidth, video.videoHeight));
    canvas.width = Math.round(video.videoWidth * ratio);
    canvas.height = Math.round(video.videoHeight * ratio);
    const ctx = canvas.getContext('2d');
    const x = video.hasAttribute('data-flip-x'), y = video.hasAttribute('data-flip-y');
    ctx.setTransform(x ? -1 : 1, 0, 0, y ? -1 : 1, x ? canvas.width : 0, y ? canvas.height : 0);
    ctx.drawImage(video, 0, 0, canvas.width, canvas.height);
    const jpg = await new Promise(resolve => canvas.toBlob(resolve, 'image/jpeg', quality));
    if (jpg?.type === 'image/jpeg' && jpg.size > 0 && jpg.size <= 512 * 1024) return jpg;
  }
}

function reportView({ report, text }) {
  const result = element('div', '', 'probe-report');
  function paragraph(heading, detail) {
    if (detail) result.append(element('h3', heading), element('p', detail));
  }
  paragraph('环境概况', report?.scene);
  for (const [kind, title] of [['people', '人员'], ['objects', '物体与障碍']]) {
    if (!Array.isArray(report?.[kind]) || !report[kind].length) continue;
    result.append(element('h3', title));
    for (const { name, detail } of report[kind]) {
      const line = element('p');
      line.append(element('strong', name, kind), document.createTextNode(detail || ''));
      result.append(line);
    }
  }
  paragraph('前方通路', report?.path);
  if (!result.childElementCount) result.append(element('p', text || '未识别到环境信息，请重试。'));
  return result;
}

export function createFeatures({ recording, video, onSwitch, release }) {
  const carButton = document.querySelector('#switch-car');
  const title = document.querySelector('#car-title');
  const probe = document.querySelector('#environment');
  let selected = { id: 'default', name: '' };
  try {
    const saved = JSON.parse(localStorage.getItem(selectionKey));
    if (validCar(saved)) selected = saved;
  } catch {}
  function updateTitle() {
    title.textContent = recording ? '录制模式' : selected.name || '微联小车';
    carButton.setAttribute('aria-label', selected.name ? '切换小车，当前为' + selected.name : '切换小车');
  }
  updateTitle();

  const dialog = element('dialog', '', 'control-dialog');
  const heading = element('h2');
  heading.id = 'control-heading';
  dialog.setAttribute('aria-labelledby', heading.id);
  const dismiss = element('button', '×');
  dismiss.setAttribute('aria-label', '关闭');
  const content = element('div', '', 'dialog-body');
  dialog.append(heading, dismiss, content);
  document.querySelector('#fullscreen-shell').append(dialog);
  let pending;
  function cancel() {
    if (!pending) return;
    clearTimeout(pending.timer);
    pending.controller.abort();
    pending = null;
    if (dialog.open && dialog.close) dialog.close();
    else dialog.removeAttribute('open');
  }
  dismiss.onclick = cancel;
  dialog.oncancel = cancel;
  dialog.onclick = event => {
    const box = dialog.getBoundingClientRect();
    if (event.target === dialog && (event.clientX < box.left || event.clientX > box.right ||
        event.clientY < box.top || event.clientY > box.bottom)) cancel();
  };

  function open(name, message, limit) {
    cancel();
    release();
    const controller = new AbortController();
    pending = { controller, timer: setTimeout(() => {
      controller.abort();
      content.textContent = '请求超时，请重试。';
    }, limit) };
    heading.textContent = name;
    content.replaceChildren(element('p', message, 'progress'));
    if (dialog.showModal) dialog.showModal();
    else dialog.setAttribute('open', '');
    return controller.signal;
  }
  function failed(signal, message) {
    if (signal === pending?.controller.signal) content.textContent = signal.aborted ? '请求超时，请重试。' : message;
  }
  function finish(signal) {
    if (signal === pending?.controller.signal) clearTimeout(pending.timer);
  }

  carButton.onclick = async () => {
    const signal = open('切换小车', '正在读取小车列表…', 9000);
    try {
      const res = await fetch('./cars', { signal, cache: 'no-store', redirect: 'error' });
      const { cars } = await res.json();
      if (signal.aborted) return;
      if (!res.ok || !Array.isArray(cars) || !cars.some(validCar)) throw Error();
      content.replaceChildren();
      for (const { id, name, online } of cars.filter(validCar)) {
        const row = element('button', '', 'car-row');
        row.setAttribute('aria-pressed', String(selected.id === id));
        row.append(element('span', name), element('small', online ? '在线' : '离线', online ? 'online' : ''));
        row.onclick = () => {
          cancel();
          if (selected.id === id) return;
          selected = { id, name };
          try { localStorage.setItem(selectionKey, JSON.stringify(selected)); } catch {}
          updateTitle();
          onSwitch();
        };
        content.append(row);
      }
    } catch { failed(signal, '读取小车列表失败，请重试。'); }
    finally { finish(signal); }
  };

  probe.onclick = async () => {
    if (probe.disabled) return;
    const signal = open('环境探测', '正在分析小车视角…', 45000);
    try {
      const body = await snapshot(video);
      if (signal.aborted) return;
      if (!body) return failed(signal, '无法截取小车画面，请重试。');
      const res = await fetch('./environment', {
        method: 'POST', headers: { 'Content-Type': 'image/jpeg' }, body, signal, redirect: 'error',
      });
      const data = await res.json();
      if (signal.aborted) return;
      if (!res.ok) return failed(signal, data.error || '探测失败，请稍后重试。');
      content.replaceChildren(reportView(data));
    } catch { failed(signal, '环境探测失败，请稍后重试。'); }
    finally { finish(signal); }
  };
  return {
    carId: () => selected.id, cancel,
    cancelProbe() { if (heading.textContent === '环境探测') cancel(); },
  };
}
