'use strict';

// Shared core: helpers, requests, dialogs, the busy state and the device
// status. The create view (app.js), the queue and the management views build on it.

const $ = (id) => document.getElementById(id);
const SVG_NS = 'http://www.w3.org/2000/svg';

/** Builds one element. Text is set as text, never parsed, so names from the device stay inert. */
function h(tag, attrs, ...children) {
  const element = document.createElement(tag);
  Object.entries(attrs || {}).forEach(([name, value]) => {
    if (value === undefined || value === null || value === false) return;
    if (name === 'class') element.className = value;
    else if (name === 'text') element.textContent = String(value);
    else if (name === 'dataset') Object.assign(element.dataset, value);
    else if (name.startsWith('on') && typeof value === 'function') element.addEventListener(name.slice(2).toLowerCase(), value);
    else if (name === 'value') element.value = value;
    else if (name === 'checked' || name === 'disabled' || name === 'selected') element[name] = Boolean(value);
    else element.setAttribute(name, value === true ? '' : String(value));
  });
  children.flat(Infinity).forEach((child) => {
    if (child === undefined || child === null || child === false) return;
    element.append(child instanceof Node ? child : document.createTextNode(String(child)));
  });
  return element;
}

function icon(name) {
  const svg = document.createElementNS(SVG_NS, 'svg');
  svg.setAttribute('class', 'icon');
  const use = document.createElementNS(SVG_NS, 'use');
  use.setAttribute('href', `#${name}`);
  svg.append(use);
  return svg;
}

const state = {
  catalog: null,
  latestBackend: null,
  latestDevice: null,
  busy: null,
  upscaleController: null,
  tokenController: null,
  tokenSequence: 0,
  baseImage: null,
  maskImage: null,
  referenceImages: [],
  upscaleImage: null,
  upscaleResultUrl: null,
  deviceRequestActive: false
};

// Listeners the views plug in: an entered view, the busy state, a new catalog.
const views = { enter: Object.create(null), busy: [], catalog: [], current: 'create' };

function onViewEnter(name, listener) {
  if (!views.enter[name]) views.enter[name] = [];
  views.enter[name].push(listener);
}

function onBusy(listener) {
  views.busy.push(listener);
}

function onCatalog(listener) {
  views.catalog.push(listener);
}

function switchView(name) {
  if (!document.querySelector(`[data-view-pane="${name}"]`)) return;
  views.current = name;
  document.querySelectorAll('[data-view-pane]').forEach((pane) => {
    pane.hidden = pane.dataset.viewPane !== name;
  });
  document.querySelectorAll('#viewTabs .tab').forEach((tab) => {
    if (tab.dataset.view === name) tab.setAttribute('aria-current', 'page');
    else tab.removeAttribute('aria-current');
  });
  window.scrollTo({ top: 0, behavior: 'auto' });
  (views.enter[name] || []).forEach((listener) => listener());
}

const schedulerNames = {
  dpm: 'DPM++ 2M', dpm_karras: 'DPM++ 2M Karras',
  dpm_sde: 'DPM++ SDE', dpm_sde_karras: 'DPM++ SDE Karras',
  euler: 'Euler', euler_karras: 'Euler Karras',
  euler_a: 'Euler A', euler_a_karras: 'Euler A Karras', lcm: 'LCM'
};
const stateNames = {
  idle: '空闲', starting: '启动中', running: '运行中', error: '错误',
  ready: '就绪', available: '可用', unavailable: '不可用', unknown: '未知'
};

function translatedState(value) {
  if (!value) return '未知';
  return stateNames[String(value).toLowerCase()] || String(value);
}

function isAbort(error) {
  return Boolean(error) && error.name === 'AbortError';
}

function errorText(error) {
  if (!error) return '发生未知错误';
  return error.message || String(error);
}

function toast(message, type = 'info', duration) {
  const item = document.createElement('div');
  item.className = `toast ${type}`;
  item.setAttribute('role', type === 'error' ? 'alert' : 'status');
  const dot = document.createElement('span');
  dot.className = 'toast-dot';
  const text = document.createElement('div');
  text.className = 'toast-message';
  text.textContent = String(message);
  const close = document.createElement('button');
  close.className = 'toast-close';
  close.type = 'button';
  close.setAttribute('aria-label', '关闭通知');
  close.textContent = '×';
  close.addEventListener('click', () => item.remove());
  item.append(dot, text, close);
  $('toastRegion').appendChild(item);
  window.setTimeout(() => item.remove(), duration || (type === 'error' ? 9000 : 4500));
}

async function request(path, options = {}) {
  let response;
  try {
    response = await fetch(path, { cache: 'no-store', ...options });
  } catch (error) {
    if (isAbort(error)) throw error;
    throw new Error(`无法连接 LocalDream 服务：${errorText(error)}`);
  }
  if (!response.ok) {
    let detail = '';
    try {
      const body = await response.text();
      if (body) {
        try {
          const parsed = JSON.parse(body);
          detail = parsed.error || parsed.message || body;
        } catch (_) {
          detail = body;
        }
      }
    } catch (_) { /* The status code remains useful when the body is unreadable. */ }
    const suffix = detail ? `：${detail.slice(0, 600)}` : '';
    throw new Error(`请求失败（HTTP ${response.status}）${suffix}`);
  }
  return response;
}

async function fetchJson(path, options = {}) {
  const response = await request(path, options);
  if (response.status === 204) return null;
  const text = await response.text();
  if (!text.trim()) return null;
  try {
    return JSON.parse(text);
  } catch (_) {
    throw new Error(`${path} 返回了无效 JSON`);
  }
}

function jsonOptions(payload, signal) {
  return {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
    signal
  };
}

function sleep(ms, signal) {
  return new Promise((resolve, reject) => {
    if (signal && signal.aborted) {
      reject(new DOMException('Aborted', 'AbortError'));
      return;
    }
    function aborted() {
      window.clearTimeout(timer);
      if (signal) signal.removeEventListener('abort', aborted);
      reject(new DOMException('Aborted', 'AbortError'));
    }
    const timer = window.setTimeout(() => {
      if (signal) signal.removeEventListener('abort', aborted);
      resolve();
    }, ms);
    if (signal) signal.addEventListener('abort', aborted, { once: true });
  });
}

function formatBytes(bytes) {
  const value = Number(bytes);
  if (!Number.isFinite(value) || value < 0) return '—';
  if (value < 1024) return `${value} B`;
  const units = ['KiB', 'MiB', 'GiB', 'TiB'];
  let size = value / 1024;
  let unit = 0;
  while (size >= 1024 && unit < units.length - 1) {
    size /= 1024;
    unit += 1;
  }
  return `${size.toFixed(size >= 100 || unit === 0 ? 0 : (size >= 10 ? 1 : 2))} ${units[unit]}`;
}

function formatDuration(ms) {
  const value = Number(ms);
  if (!Number.isFinite(value) || value < 0) return '—';
  if (value < 1000) return `${Math.round(value)} ms`;
  if (value < 60000) return `${(value / 1000).toFixed(1)} s`;
  return `${Math.floor(value / 60000)} 分 ${Math.round((value % 60000) / 1000)} 秒`;
}

function formatTime(timestamp) {
  const date = new Date(Number(timestamp));
  return Number.isNaN(date.getTime()) ? '—' : date.toLocaleString();
}

function setInlineStatus(element, message, type = '') {
  element.textContent = message || '';
  element.classList.toggle('error', type === 'error');
  element.classList.toggle('success', type === 'success');
}

/**
 * One modal over the page. Returns a function that closes it; [onDismiss] runs
 * whenever the modal closes except through the returned function's callers
 * that already acted.
 */
function openModal(title, body, footer, className, onDismiss) {
  let open = true;
  const dismiss = () => {
    if (!open) return;
    open = false;
    overlay.remove();
    if (previous && previous.focus) previous.focus();
    if (onDismiss) onDismiss();
  };
  const close = h('button', { class: 'button small icon-only ghost', type: 'button', 'aria-label': '关闭', onclick: dismiss }, icon('i-x'));
  const box = h('div', { class: `modal-box${className ? ` ${className}` : ''}`, role: 'dialog', 'aria-modal': 'true', 'aria-label': title },
    h('div', { class: 'modal-head' }, h('h2', { text: title }), close),
    h('div', { class: 'modal-body' }, body),
    footer ? h('div', { class: 'modal-foot' }, footer) : null);
  const overlay = h('div', { class: 'modal', onclick: (event) => { if (event.target === overlay) dismiss(); } }, box);
  overlay.addEventListener('keydown', (event) => {
    if (event.key === 'Escape') {
      event.preventDefault();
      dismiss();
    }
  });
  const previous = document.activeElement;
  $('modalRoot').replaceChildren(overlay);
  const first = box.querySelector('button, input, select, textarea, a');
  if (first) first.focus();
  return dismiss;
}

/** Resolves true for the confirming button, false for anything else. */
function confirmDialog(title, text, confirmLabel, destructive) {
  return new Promise((resolve) => {
    const dismiss = openModal(
      title,
      h('p', { class: 'modal-text', text }),
      h('div', { class: 'button-row' },
        h('button', { class: 'button', type: 'button', onclick: () => { dismiss(); resolve(false); } }, '取消'),
        h('button', {
          class: `button ${destructive ? 'danger' : 'primary'}`,
          type: 'button',
          onclick: () => { resolve(true); dismiss(); }
        }, confirmLabel || '确定')),
      'small',
      () => resolve(false)
    );
  });
}

function setBusy(kind, message) {
  state.busy = kind;
  $('activity').hidden = !kind;
  $('activityText').textContent = message || '';
  if (kind && state.tokenController) {
    state.tokenController.abort();
    state.tokenController = null;
  }
  updateControlStates();
}

function setActivity(message) {
  $('activityText').textContent = message || '';
}

function selectedModel() {
  if (!state.catalog) return null;
  return state.catalog.models.find((model) => model.id === $('modelSelect').value) || null;
}

function selectedUpscaler() {
  if (!state.catalog) return null;
  return state.catalog.upscalers.find((item) => item.id === $('upscalerSelect').value) || null;
}

// While something runs, this generic pass locks the create view's controls
// only; the views refine their own controls in their busy listeners.
function updateControlStates() {
  const busy = Boolean(state.busy);
  document.querySelectorAll('#createView button, #createView input, #createView select, #createView textarea').forEach((control) => {
    control.disabled = busy && !control.hasAttribute('data-allow-busy');
  });
  if (!busy) {
    const hasModels = Boolean(state.catalog && state.catalog.models.length);
    const model = selectedModel();
    const hasUpscalers = Boolean(state.catalog && state.catalog.upscalers.length);
    $('modelSelect').disabled = !hasModels;
    $('loadModel').disabled = !model;
    $('generateButton').disabled = !model;
    $('tokenizeButton').disabled = !model;
    $('stopBackend').disabled = !(state.latestBackend && state.latestBackend.serving_model_id) && !model;
    $('upscalerSelect').disabled = !hasUpscalers;
    $('upscaleInput').disabled = !hasUpscalers;
    $('upscaleButton').disabled = !hasUpscalers || !state.upscaleImage || !selectedUpscaler();
    const imageInputsEnabled = Boolean(state.catalog && state.catalog.use_img2img);
    $('baseImageInput').disabled = !imageInputsEnabled;
    $('maskImageInput').disabled = !imageInputsEnabled;
    $('referenceImagesInput').disabled = !imageInputsEnabled;
    $('denoiseRange').disabled = !imageInputsEnabled;
    $('denoiseInput').disabled = !imageInputsEnabled;
    if (!hasModels) {
      $('promptInput').disabled = true;
      $('negativePromptInput').disabled = true;
    }
  }
  $('cancelUpscale').hidden = state.busy !== 'upscale';
  $('upscaleButton').hidden = state.busy === 'upscale';
  views.busy.forEach((listener) => listener(state.busy));
}

function formatKb(kb) {
  const value = Number(kb);
  if (!Number.isFinite(value) || value < 0) return '—';
  const gib = value / (1024 * 1024);
  if (gib >= 1) return `${gib.toFixed(gib >= 10 ? 1 : 2)} GiB`;
  return `${(value / 1024).toFixed(0)} MiB`;
}

function formatTemperature(value) {
  const number = Number(value);
  return value === null || value === undefined || !Number.isFinite(number) ? '不可用' : `${number.toFixed(1)} °C`;
}

function updateBackend(backend) {
  if (!backend) return;
  state.latestBackend = backend;
  const backendState = String(backend.state || 'unknown').toLowerCase();
  $('backendState').textContent = translatedState(backendState);
  $('backendState').dataset.state = backendState;
  const model = state.catalog && backend.serving_model_id
    ? state.catalog.models.find((item) => item.id === backend.serving_model_id)
    : null;
  $('backendModel').textContent = backend.serving_model_id === '__upscaler__'
    ? '独立图像放大'
    : (model ? model.name : (backend.serving_model_id || '未加载模型'));
  const details = [];
  if (backend.width && backend.height) details.push(`${backend.width} × ${backend.height}`);
  if (backend.message) details.push(String(backend.message));
  if (!details.length) details.push(backendState === 'running' ? '服务运行中' : '等待后端状态');
  $('backendDetail').textContent = details.join(' · ');
  if (!state.busy) updateControlStates();
}

function updateDevice(data) {
  state.latestDevice = data;
  $('deviceName').textContent = data.device || '未知设备';
  $('deviceSoc').textContent = `SoC ${data.soc || '不可用'}`;
  const memory = data.memory || {};
  const total = Number(memory.total_kb);
  const available = Number(memory.available_kb);
  let ramUsed = null;
  if (Number.isFinite(total) && total > 0 && Number.isFinite(available)) {
    const usedRatio = Math.max(0, Math.min(1, (total - available) / total));
    ramUsed = Math.round(usedRatio * 100);
    $('ramPercent').textContent = `${ramUsed}% 已用`;
    $('ramValue').textContent = `${formatKb(available)} 可用`;
    $('ramDetail').textContent = `总计 ${formatKb(total)} · 已用 ${formatKb(Math.max(0, total - available))}`;
    $('ramBar').style.width = `${usedRatio * 100}%`;
  } else {
    $('ramPercent').textContent = '—';
    $('ramValue').textContent = '不可用';
    $('ramDetail').textContent = '设备未提供有效内存数据';
    $('ramBar').style.width = '0%';
  }
  const cpu = data.cpu || {};
  const usage = Number(cpu.usage_percent);
  let cpuText = '不可用';
  if (cpu.usage_percent !== null && cpu.usage_percent !== undefined && Number.isFinite(usage)) {
    const normalized = Math.max(0, Math.min(100, usage));
    cpuText = `${normalized.toFixed(0)}%`;
    $('cpuBar').style.width = `${normalized}%`;
  } else {
    $('cpuBar').style.width = '0%';
  }
  $('cpuUsage').textContent = cpuText;
  $('cpuTemp').textContent = formatTemperature(cpu.temperature_c);
  $('batteryTemp').textContent = formatTemperature(data.battery_temperature_c);
  const npu = data.npu || {};
  $('npuState').textContent = npu.available ? translatedState(npu.state) : '不可用';
  $('npuDetail').textContent = npu.available
    ? [npu.model, npu.state ? `状态：${translatedState(npu.state)}` : ''].filter(Boolean).join(' · ') || 'NPU 可用'
    : '设备报告 NPU 不可用';
  updateBackend(data.backend);
  const parsedTime = data.timestamp ? new Date(data.timestamp) : new Date();
  $('deviceTimestamp').textContent = Number.isNaN(parsedTime.getTime()) ? new Date().toLocaleTimeString() : parsedTime.toLocaleTimeString();
  $('deviceError').hidden = true;
  $('connection').className = 'connection online';
  $('connectionText').textContent = '设备已连接';
  $('miniStatus').textContent = `CPU ${cpuText} · ${formatTemperature(cpu.temperature_c)} · RAM ${ramUsed === null ? '—' : `${ramUsed}%`}`;
}

async function refreshDeviceStatus() {
  if (state.deviceRequestActive) return;
  state.deviceRequestActive = true;
  try {
    const data = await fetchJson('/device-status');
    updateDevice(data);
  } catch (error) {
    if (!isAbort(error)) {
      $('connection').className = 'connection offline';
      $('connectionText').textContent = '连接中断';
      // Some systems freeze an app a minute after it leaves the foreground,
      // even with a service running; the page then only times out.
      $('deviceError').textContent = `${errorText(error)}（将自动重试）。如果手机上的 Local Dream 已退到后台或熄屏，请让它回到网页访问的黑屏界面。`;
      $('deviceError').hidden = false;
    }
  } finally {
    state.deviceRequestActive = false;
  }
}
