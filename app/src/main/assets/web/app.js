'use strict';

// The create view: model catalog, backend activation, token count, image
// inputs and the standalone upscaler. Generation itself goes through the
// device-side batch queue (batch.js).

function addBadge(text, accent) {
  const badge = document.createElement('span');
  badge.className = `badge${accent ? ' accent' : ''}`;
  badge.textContent = text;
  $('modelBadges').appendChild(badge);
}

function ensureScheduler(value) {
  const scheduler = value || 'dpm';
  let option = Array.from($('schedulerSelect').options).find((item) => item.value === scheduler);
  if (!option) {
    option = document.createElement('option');
    option.value = scheduler;
    option.textContent = schedulerNames[scheduler] || scheduler;
    $('schedulerSelect').appendChild(option);
  }
  $('schedulerSelect').value = scheduler;
}

function getResolution() {
  const model = selectedModel();
  if (model && model.resolutions.length) {
    const parts = $('resolutionSelect').value.split('x');
    return { width: Number(parts[0]), height: Number(parts[1]) };
  }
  return { width: Number($('widthInput').value), height: Number($('heightInput').value) };
}

function getAspectRatio() {
  const model = selectedModel();
  return model && model.resolutions.length ? $('aspectRatioPreset').value : $('aspectRatio').value;
}

function renderResolutions(model, preferred) {
  const hasPresets = model.resolutions.length > 0;
  $('resolutionPresetField').hidden = !hasPresets;
  $('aspectPresetField').hidden = !hasPresets;
  $('resolutionCustomFields').hidden = hasPresets;
  $('resolutionSelect').replaceChildren();
  if (hasPresets) {
    const previous = preferred || getResolutionSafely();
    let selectedIndex = -1;
    model.resolutions.forEach((pair, index) => {
      const width = Number(pair[0]);
      const height = Number(pair[1]);
      const option = document.createElement('option');
      option.value = `${width}x${height}`;
      option.textContent = `${width} × ${height} · ${width === height ? '方形' : (width > height ? '横向' : '纵向')}`;
      $('resolutionSelect').appendChild(option);
      if (previous && previous.width === width && previous.height === height) selectedIndex = index;
    });
    if (selectedIndex < 0) {
      selectedIndex = model.resolutions.findIndex((pair) => Number(pair[0]) === model.generation_size && Number(pair[1]) === model.generation_size);
    }
    $('resolutionSelect').selectedIndex = selectedIndex >= 0 ? selectedIndex : 0;
  } else {
    const size = Number(model.generation_size) > 0 ? Number(model.generation_size) : 512;
    $('widthInput').value = size;
    $('heightInput').value = size;
  }
}

function getResolutionSafely() {
  try {
    const resolution = getResolution();
    return resolution.width > 0 && resolution.height > 0 ? resolution : null;
  } catch (_) {
    return null;
  }
}

function applyModel(model, preserveResolution = false) {
  if (!model) return;
  const previous = preserveResolution ? getResolutionSafely() : null;
  const defaults = model.defaults || {};
  $('modelDescription').textContent = model.description || '设备未提供模型描述。';
  $('modelBadges').replaceChildren();
  addBadge(model.run_on_cpu ? 'CPU 后端' : 'NPU 后端', true);
  if (model.is_sdxl) addBadge('SDXL');
  if (model.is_anima) addBadge('Anima');
  if (model.is_custom) addBadge('自定义模型');
  if (model.dit_kind) addBadge(`DiT · ${model.dit_kind}`);
  addBadge(`基准 ${model.generation_size || 512}px`);
  $('promptInput').value = defaults.prompt || '';
  $('negativePromptInput').value = defaults.negative_prompt || '';
  $('stepsInput').value = Math.max(1, Math.round(Number(defaults.steps) || 20));
  $('cfgInput').value = Number.isFinite(Number(defaults.cfg)) ? Number(defaults.cfg) : 7;
  ensureScheduler(defaults.scheduler);
  renderResolutions(model, previous);
  // CPU packages can also run on the GPU through OpenCL; NPU packages cannot.
  $('runtimeSelect').closest('.field').hidden = !model.run_on_cpu;
  // The runtime picker fills the third cell of the second row; denoise then takes one.
  $('denoiseField').style.gridColumn = model.run_on_cpu ? 'auto' : 'span 2';
  $('tokenStatus').textContent = '提示词已改变，可重新计算 Token。';
  $('tokenStatus').className = 'inline-status';
  setInlineStatus($('modelStatus'), '默认参数已载入。点击“加载模型”以启动对应后端。');
  views.catalog.forEach((listener) => listener(state.catalog));
  updateControlStates();
}

function renderCatalog(catalog, previousModelId, previousUpscalerId) {
  state.catalog = {
    use_img2img: catalog.use_img2img !== false,
    models: Array.isArray(catalog.models) ? catalog.models.filter((model) => model && model.id).map((model) => ({
      ...model,
      name: model.name || model.id,
      description: model.description || '',
      generation_size: Number(model.generation_size) || 512,
      defaults: model.defaults || {},
      resolutions: Array.isArray(model.resolutions) ? model.resolutions.filter((pair) => Array.isArray(pair) && Number(pair[0]) > 0 && Number(pair[1]) > 0) : []
    })) : [],
    upscalers: Array.isArray(catalog.upscalers) ? catalog.upscalers.filter((item) => item.id && item.path) : []
  };
  const models = state.catalog.models;
  $('catalogLoading').hidden = true;
  $('generationForm').hidden = models.length === 0;
  $('catalogEmpty').hidden = models.length > 0;
  $('modelSelect').replaceChildren();
  if (!models.length) {
    $('catalogEmpty').textContent = '设备上暂无已安装模型。请先在“模型”页或 LocalDream Android 应用中安装模型，然后刷新目录。';
  } else {
    models.forEach((model) => {
      const option = document.createElement('option');
      option.value = model.id;
      option.textContent = model.name;
      $('modelSelect').appendChild(option);
    });
    const selected = models.find((model) => model.id === previousModelId) || models[0];
    $('modelSelect').value = selected.id;
    applyModel(selected, selected.id === previousModelId);
  }
  $('upscalerSelect').replaceChildren();
  if (!state.catalog.upscalers.length) {
    const option = document.createElement('option');
    option.value = '';
    option.textContent = '设备暂无可用放大模型';
    $('upscalerSelect').appendChild(option);
    setInlineStatus($('upscaleStatus'), '请先在“模型”页下载放大模型，再刷新目录。');
  } else {
    state.catalog.upscalers.forEach((upscaler) => {
      const option = document.createElement('option');
      option.value = upscaler.id;
      option.textContent = upscaler.id === 'upscaler_anime' ? '动漫图像放大' : (upscaler.id === 'upscaler_realistic' ? '真实图像放大' : upscaler.id);
      $('upscalerSelect').appendChild(option);
    });
    if (state.catalog.upscalers.some((item) => item.id === previousUpscalerId)) $('upscalerSelect').value = previousUpscalerId;
    setInlineStatus($('upscaleStatus'), '放大时会自动切换到设备放大后端。');
  }
  $('img2imgSection').hidden = !state.catalog.use_img2img;
  if (!models.length) views.catalog.forEach((listener) => listener(null));
  updateControlStates();
}

async function loadCatalog() {
  if (state.busy) return;
  const previousModelId = state.catalog ? $('modelSelect').value : null;
  const previousUpscalerId = state.catalog ? $('upscalerSelect').value : null;
  setBusy('catalog', '正在读取模型目录…');
  $('catalogLoading').hidden = false;
  $('generationForm').hidden = true;
  $('catalogEmpty').hidden = true;
  setInlineStatus($('modelStatus'), '');
  try {
    const catalog = await fetchJson('/models');
    renderCatalog(catalog, previousModelId, previousUpscalerId);
    if (state.catalog.models.length) toast(`已读取 ${state.catalog.models.length} 个生成模型`, 'success');
  } catch (error) {
    state.catalog = null;
    $('catalogLoading').hidden = true;
    $('generationForm').hidden = true;
    $('catalogEmpty').hidden = false;
    $('catalogEmpty').textContent = `${errorText(error)}。点击右上角刷新按钮重试。`;
    $('upscalerSelect').replaceChildren(new Option('目录不可用', ''));
    setInlineStatus($('upscaleStatus'), '模型目录不可用，暂时无法放大。', 'error');
    views.catalog.forEach((listener) => listener(null));
    toast(errorText(error), 'error');
  } finally {
    setBusy(null);
  }
}

function backendMatches(status, modelId, width, height) {
  return Boolean(status) && status.state === 'running' && status.serving_model_id === modelId &&
    Number(status.width) === Number(width) && Number(status.height) === Number(height);
}

async function checkHealth(signal) {
  try {
    const response = await request('/health', { signal });
    return response.ok;
  } catch (error) {
    if (isAbort(error)) throw error;
    return false;
  }
}

async function waitForBackend(modelId, width, height, signal, onUpdate) {
  const deadline = Date.now() + 180000;
  let failures = 0;
  let errorStreak = 0;
  while (Date.now() < deadline) {
    if (signal && signal.aborted) throw new DOMException('Aborted', 'AbortError');
    try {
      const status = await fetchJson('/status', { signal });
      failures = 0;
      updateBackend(status);
      if (status.state === 'error' && (!status.serving_model_id || status.serving_model_id === modelId)) {
        errorStreak += 1;
        if (errorStreak >= 2) throw new Error(status.message || '后端启动失败，请查看设备日志。');
      } else {
        errorStreak = 0;
      }
      if (backendMatches(status, modelId, width, height) && await checkHealth(signal)) {
        onUpdate('后端健康检查通过，模型已就绪。');
        return status;
      }
      const seconds = Math.max(0, Math.round((deadline - Date.now()) / 1000));
      onUpdate(`正在等待模型就绪… 剩余约 ${seconds} 秒`);
    } catch (error) {
      if (isAbort(error)) throw error;
      if (errorStreak >= 2) throw error;
      failures += 1;
      if (failures >= 5) throw new Error(`读取后端状态失败：${errorText(error)}`);
      onUpdate('暂时无法读取后端状态，正在重试…');
    }
    await sleep(850, signal);
  }
  throw new Error('等待后端就绪超时（180 秒）。请检查设备状态或后端错误信息。');
}

async function activateModel(model, width, height, signal, force, onUpdate) {
  if (!force) {
    try {
      const current = await fetchJson('/status', { signal });
      updateBackend(current);
      if (backendMatches(current, model.id, width, height) && await checkHealth(signal)) {
        onUpdate('当前模型已就绪。');
        return;
      }
    } catch (error) {
      if (isAbort(error)) throw error;
    }
  }
  onUpdate(`正在请求加载 ${model.name || model.id}…`);
  await fetchJson('/select', jsonOptions({ model_id: model.id, width, height }, signal));
  await waitForBackend(model.id, width, height, signal, onUpdate);
}

async function loadSelectedModel() {
  const model = selectedModel();
  if (!model || state.busy) return;
  const { width, height } = getResolution();
  if (!validResolution(width, height)) return;
  setBusy('select', '正在加载模型…');
  try {
    await activateModel(model, width, height, undefined, true, (message) => {
      setActivity(message);
      setInlineStatus($('modelStatus'), message);
    });
    setInlineStatus($('modelStatus'), `${model.name} 已就绪 · ${width} × ${height}`, 'success');
    toast('模型已就绪，可以开始生成。', 'success');
  } catch (error) {
    setInlineStatus($('modelStatus'), errorText(error), 'error');
    toast(errorText(error), 'error');
  } finally {
    setBusy(null);
  }
}

function validResolution(width, height) {
  if (!Number.isInteger(width) || !Number.isInteger(height) || width < 64 || height < 64 || width > 2048 || height > 2048) {
    toast('宽度和高度必须是 64 至 2048 之间的整数。', 'error');
    return false;
  }
  return true;
}

async function stopBackend() {
  if (state.busy) return;
  const target = (state.latestBackend && state.latestBackend.serving_model_id) || $('modelSelect').value;
  if (!target) {
    toast('当前没有可停止的后端模型。');
    return;
  }
  setBusy('stop', '正在停止后端…');
  try {
    await fetchJson('/stop', jsonOptions({ model_id: target }));
    setInlineStatus($('modelStatus'), '停止请求已发送，正在确认后端状态…');
    const deadline = Date.now() + 15000;
    while (Date.now() < deadline) {
      const status = await fetchJson('/status');
      updateBackend(status);
      if (status.state === 'idle') break;
      await sleep(700);
    }
    setInlineStatus($('modelStatus'), '后端停止请求已完成。', 'success');
    toast('后端停止请求已发送。', 'success');
  } catch (error) {
    setInlineStatus($('modelStatus'), errorText(error), 'error');
    toast(errorText(error), 'error');
  } finally {
    setBusy(null);
    refreshDeviceStatus();
  }
}

async function tokenizePrompt() {
  if (state.busy || !selectedModel()) return;
  const sequence = ++state.tokenSequence;
  if (state.tokenController) state.tokenController.abort();
  const controller = new AbortController();
  state.tokenController = controller;
  $('tokenStatus').className = 'inline-status';
  $('tokenStatus').textContent = '正在计算 Token…';
  try {
    const result = await fetchJson('/tokenize', jsonOptions({ prompt: $('promptInput').value }, controller.signal));
    if (sequence !== state.tokenSequence) return;
    const count = Number(result.count);
    const maxLength = Number(result.max_length);
    const overflow = Number(result.overflow_offset);
    let message = `${Number.isFinite(count) ? count : 0} / ${Number.isFinite(maxLength) ? maxLength : '—'} Token`;
    if (Number.isFinite(overflow) && overflow >= 0) {
      message += ` · 超出部分从字符 ${overflow} 开始`;
      $('tokenStatus').classList.add('error');
    } else {
      $('tokenStatus').classList.add('success');
    }
    $('tokenStatus').textContent = message;
  } catch (error) {
    if (!isAbort(error) && sequence === state.tokenSequence) {
      $('tokenStatus').className = 'inline-status error';
      $('tokenStatus').textContent = `Token 计算失败：${errorText(error)}。请先加载模型。`;
    }
  } finally {
    if (state.tokenController === controller) state.tokenController = null;
  }
}

function isImageFile(file) {
  const validExtension = /\.(png|jpe?g)$/i.test(file.name || '');
  return /^image\/(png|jpeg)$/i.test(file.type) || (file.type === '' && validExtension);
}

function readBlobAsDataUrl(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result));
    reader.onerror = () => reject(new Error(`无法读取 ${blob.name || '图片'}。`));
    reader.readAsDataURL(blob);
  });
}

async function imageSelection(blob, name) {
  if (!isImageFile(blob)) throw new Error(`${name || '文件'} 不是 PNG 或 JPEG 图片。`);
  const dataUrl = await readBlobAsDataUrl(blob);
  const selection = { name: name || blob.name || '图片', dataUrl, blob, image: null, width: 0, height: 0 };
  try {
    selection.image = await decodeImage(dataUrl);
    selection.width = selection.image.naturalWidth;
    selection.height = selection.image.naturalHeight;
  } catch (error) {
    // The browser cannot decode it; the device decides whether it can.
    selection.image = null;
  }
  return selection;
}

function renderSelectedFile(kind, selected) {
  const prefix = kind === 'base' ? 'baseImage' : 'maskImage';
  $(`${prefix}Selected`).hidden = !selected;
  if (selected) {
    $(`${prefix}Thumb`).src = selected.dataUrl;
    $(`${prefix}Name`).textContent = selected.name;
    $(`${prefix}Subtitle`).textContent = selected.name;
  } else {
    $(`${prefix}Thumb`).removeAttribute('src');
    $(`${prefix}Subtitle`).textContent = kind === 'base' ? '用于图生图' : 'PNG / JPEG';
  }
}

async function selectSingleImage(kind, blob) {
  try {
    const selected = await imageSelection(blob);
    if (kind === 'base') state.baseImage = selected;
    else state.maskImage = selected;
    renderSelectedFile(kind, selected);
  } catch (error) {
    toast(errorText(error), 'error');
  }
}

/** Uses a picture that did not come from a file input (a history image) as the base image. */
async function setBaseImageFromBlob(blob, name) {
  const selected = await imageSelection(blob, name);
  state.baseImage = selected;
  renderSelectedFile('base', selected);
}

function renderReferences() {
  $('referenceList').replaceChildren();
  state.referenceImages.forEach((image) => {
    const remove = h('button', { class: 'button icon-only', type: 'button', title: `移除 ${image.name}` }, icon('i-x'));
    remove.addEventListener('click', () => {
      state.referenceImages = state.referenceImages.filter((candidate) => candidate.key !== image.key);
      renderReferences();
    });
    $('referenceList').append(h('div', { class: 'reference-item' },
      h('img', { src: image.dataUrl, alt: image.name }),
      h('div', { class: 'reference-name', text: image.name, title: image.name }),
      remove));
  });
  $('referenceImagesSubtitle').textContent = state.referenceImages.length ? `已添加 ${state.referenceImages.length} 张，可继续选择` : '可重复选择';
}

async function selectReferenceImages(files) {
  for (const file of files) {
    try {
      const selected = await imageSelection(file);
      state.referenceImages.push({ ...selected, key: `${Date.now()}-${Math.random().toString(16).slice(2)}` });
      renderReferences();
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }
}

function decodeImage(dataUrl) {
  return new Promise((resolve, reject) => {
    const image = new Image();
    image.onload = () => resolve(image);
    image.onerror = () => reject(new Error('浏览器无法解码所选图片。'));
    image.src = dataUrl;
  });
}

async function selectUpscaleImage(file) {
  try {
    const selected = await imageSelection(file);
    const image = await decodeImage(selected.dataUrl);
    if (!image.naturalWidth || !image.naturalHeight) throw new Error('图片尺寸无效。');
    state.upscaleImage = { name: selected.name, dataUrl: selected.dataUrl, image, width: image.naturalWidth, height: image.naturalHeight };
    $('upscaleSource').src = selected.dataUrl;
    $('upscaleSource').hidden = false;
    $('upscaleSourcePlaceholder').hidden = true;
    $('upscaleSourceLabel').textContent = `原图 · ${image.naturalWidth} × ${image.naturalHeight}`;
    $('upscaleFileSubtitle').textContent = `${selected.name} · ${image.naturalWidth} × ${image.naturalHeight}`;
    clearUpscaleResult();
    setInlineStatus($('upscaleStatus'), '图片已解码，可以开始放大。', 'success');
  } catch (error) {
    state.upscaleImage = null;
    toast(errorText(error), 'error');
  } finally {
    updateControlStates();
  }
}

function clearUpscaleResult() {
  if (state.upscaleResultUrl) {
    URL.revokeObjectURL(state.upscaleResultUrl);
    state.upscaleResultUrl = null;
  }
  $('upscaleResult').hidden = true;
  $('upscaleResult').removeAttribute('src');
  $('upscaleResultPlaceholder').hidden = false;
  $('downloadUpscale').hidden = true;
  $('downloadUpscale').removeAttribute('href');
}

function imageToRgb(imageInfo) {
  const canvas = $('rgbCanvas');
  canvas.width = imageInfo.width;
  canvas.height = imageInfo.height;
  const context = canvas.getContext('2d', { willReadFrequently: true });
  if (!context) throw new Error('浏览器无法创建图像处理画布。');
  context.clearRect(0, 0, canvas.width, canvas.height);
  context.drawImage(imageInfo.image, 0, 0, canvas.width, canvas.height);
  let rgba;
  try {
    rgba = context.getImageData(0, 0, canvas.width, canvas.height).data;
  } catch (error) {
    throw new Error(`无法读取图片像素：${errorText(error)}`);
  }
  const rgb = new Uint8Array(imageInfo.width * imageInfo.height * 3);
  for (let source = 0, target = 0; target < rgb.length; source += 4) {
    rgb[target++] = rgba[source];
    rgb[target++] = rgba[source + 1];
    rgb[target++] = rgba[source + 2];
  }
  return rgb;
}

async function upscale() {
  if (state.busy || !state.upscaleImage) return;
  const upscaler = selectedUpscaler();
  if (!upscaler) {
    toast('请选择一个可用放大模型。', 'error');
    return;
  }
  const controller = new AbortController();
  state.upscaleController = controller;
  clearUpscaleResult();
  setBusy('upscale', '正在准备图像放大…');
  setInlineStatus($('upscaleStatus'), '正在将图片转换为 RGB 数据…');
  try {
    const rgb = imageToRgb(state.upscaleImage);
    const pseudoModel = { id: '__upscaler__', name: '独立图像放大' };
    await activateModel(pseudoModel, 512, 512, controller.signal, true, (message) => {
      setActivity(message);
      setInlineStatus($('upscaleStatus'), message);
    });
    setActivity('正在放大图像…');
    setInlineStatus($('upscaleStatus'), `正在上传 ${state.upscaleImage.width} × ${state.upscaleImage.height} RGB 数据并放大…`);
    const response = await request('/upscale', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/octet-stream',
        'X-Image-Width': String(state.upscaleImage.width),
        'X-Image-Height': String(state.upscaleImage.height),
        'X-Upscaler-Path': upscaler.path
      },
      body: rgb,
      signal: controller.signal
    });
    const blob = await response.blob();
    if (!blob.size) throw new Error('放大服务返回了空图像。');
    const jpeg = blob.type === 'image/jpeg' ? blob : new Blob([blob], { type: 'image/jpeg' });
    state.upscaleResultUrl = URL.createObjectURL(jpeg);
    $('upscaleResult').src = state.upscaleResultUrl;
    $('upscaleResult').hidden = false;
    $('upscaleResultPlaceholder').hidden = true;
    $('downloadUpscale').href = state.upscaleResultUrl;
    $('downloadUpscale').download = `localdream-upscaled-${Date.now()}.jpg`;
    $('downloadUpscale').hidden = false;
    const outputWidth = response.headers.get('X-Output-Width');
    const outputHeight = response.headers.get('X-Output-Height');
    setInlineStatus($('upscaleStatus'), `放大完成${outputWidth && outputHeight ? ` · ${outputWidth} × ${outputHeight}` : ''} · ${(jpeg.size / 1024).toFixed(0)} KiB JPEG`, 'success');
    toast('图像放大完成。', 'success');
  } catch (error) {
    if (isAbort(error)) {
      setInlineStatus($('upscaleStatus'), '放大请求已取消；后端任务可能仍在运行。');
    } else {
      setInlineStatus($('upscaleStatus'), `放大失败：${errorText(error)}`, 'error');
      toast(errorText(error), 'error');
    }
  } finally {
    state.upscaleController = null;
    setBusy(null);
    refreshDeviceStatus();
  }
}

/** The form as one job description, or null when it is not valid. */
function readGenerationParams() {
  const model = selectedModel();
  if (!model) return null;
  if (!$('generationForm').reportValidity()) return null;
  const { width, height } = getResolution();
  if (!validResolution(width, height)) return null;
  const steps = Number($('stepsInput').value);
  const cfg = Number($('cfgInput').value);
  const denoise = Number($('denoiseInput').value);
  if (!Number.isInteger(steps) || steps < 1 || !Number.isFinite(cfg) || !Number.isFinite(denoise)) {
    toast('请检查采样步数、CFG 和去噪强度。', 'error');
    return null;
  }
  let seed = null;
  const seedText = $('seedInput').value.trim();
  if (seedText !== '') {
    seed = Number(seedText);
    if (!Number.isInteger(seed) || seed < 0 || seed > 4294967295) {
      toast('随机种子需为 0 到 4294967295 之间的整数。', 'error');
      return null;
    }
  }
  return {
    model,
    width,
    height,
    steps,
    cfg,
    denoise,
    scheduler: $('schedulerSelect').value,
    aspectRatio: getAspectRatio() || null,
    useOpenCl: $('runtimeSelect').value === 'opencl',
    prompt: $('promptInput').value,
    negativePrompt: $('negativePromptInput').value,
    seed
  };
}

$('generationForm').addEventListener('submit', (event) => {
  event.preventDefault();
  if (state.busy) return;
  Batch.runFromForm();
});
$('modelSelect').addEventListener('change', () => applyModel(selectedModel()));
$('loadModel').addEventListener('click', loadSelectedModel);
$('stopBackend').addEventListener('click', stopBackend);
$('reloadCatalog').addEventListener('click', loadCatalog);
$('refreshDevice').addEventListener('click', refreshDeviceStatus);
$('tokenizeButton').addEventListener('click', tokenizePrompt);
$('promptInput').addEventListener('input', () => {
  state.tokenSequence += 1;
  if (state.tokenController) {
    state.tokenController.abort();
    state.tokenController = null;
  }
  $('tokenStatus').className = 'inline-status';
  $('tokenStatus').textContent = '提示词已改变，可重新计算 Token。';
});
$('cancelUpscale').addEventListener('click', () => {
  if (state.upscaleController) state.upscaleController.abort();
});
$('denoiseRange').addEventListener('input', () => { $('denoiseInput').value = $('denoiseRange').value; });
$('denoiseInput').addEventListener('input', () => { $('denoiseRange').value = $('denoiseInput').value; });
$('baseImageInput').addEventListener('change', (event) => {
  const file = event.target.files[0];
  if (file) selectSingleImage('base', file);
  event.target.value = '';
});
$('maskImageInput').addEventListener('change', (event) => {
  const file = event.target.files[0];
  if (file) selectSingleImage('mask', file);
  event.target.value = '';
});
$('referenceImagesInput').addEventListener('change', (event) => {
  if (event.target.files.length) selectReferenceImages(Array.from(event.target.files));
  event.target.value = '';
});
$('clearBaseImage').addEventListener('click', () => { state.baseImage = null; renderSelectedFile('base', null); });
$('clearMaskImage').addEventListener('click', () => { state.maskImage = null; renderSelectedFile('mask', null); });
$('upscaleInput').addEventListener('change', (event) => {
  const file = event.target.files[0];
  if (file) selectUpscaleImage(file);
  event.target.value = '';
});
$('upscaleButton').addEventListener('click', upscale);
window.addEventListener('beforeunload', () => {
  if (state.upscaleController) state.upscaleController.abort();
  if (state.upscaleResultUrl) URL.revokeObjectURL(state.upscaleResultUrl);
});
