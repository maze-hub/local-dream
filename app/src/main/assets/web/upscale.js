'use strict';

// Super-resolution (图像超分辨率, the same name the app uses). Both entry
// points run on the device: a picture picked here is uploaded and the JPEG
// comes back; a history picture is upscaled on the phone and stored as a new
// history entry, exactly like an upscale from the app's run screen.

const Upscale = (() => {
  const MAX_INPUT_EDGE = 2048;
  const SCALES = [2, 3, 4];

  // The model only runs at 4x; the smaller scales resize that result.
  function scalesFor(width, height) {
    const long = Math.max(width, height);
    return SCALES.filter((scale) => long * scale <= MAX_INPUT_EDGE * 4);
  }

  function upscalerOptions(selectedId) {
    const installed = state.catalog ? state.catalog.upscalers : [];
    if (!installed.length) return [h('option', { value: '' }, '设备上没有已安装的超分模型')];
    return installed.map((item) => h('option', { value: item.id, selected: item.id === selectedId }, upscalerName(item.id)));
  }

  function scaleField(id, allowed, value) {
    const select = h('select', { class: 'select', id });
    allowed.forEach((scale) => select.append(h('option', { value: String(scale), selected: scale === value }, `${scale} 倍`)));
    return select;
  }

  async function selectImage(file) {
    try {
      const selected = await imageSelection(file);
      const image = await decodeImage(selected.dataUrl);
      if (!image.naturalWidth || !image.naturalHeight) throw new Error('图片尺寸无效。');
      let blob = file;
      let dataUrl = selected.dataUrl;
      let width = image.naturalWidth;
      let height = image.naturalHeight;
      if (Math.max(width, height) > MAX_INPUT_EDGE) {
        // The 4x result of a bigger picture would exceed what the device can
        // hold; shrink the source first and say so.
        const factor = MAX_INPUT_EDGE / Math.max(width, height);
        width = Math.round(width * factor);
        height = Math.round(height * factor);
        const canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        canvas.getContext('2d').drawImage(image, 0, 0, width, height);
        const encoded = await new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.95));
        if (!encoded) throw new Error('无法在浏览器中缩小这张图片。');
        blob = encoded;
        dataUrl = await readBlobAsDataUrl(blob);
      }
      state.upscaleImage = { name: selected.name, dataUrl, blob, width, height };
      $('upscaleSource').src = dataUrl;
      $('upscaleSource').hidden = false;
      $('upscaleSourcePlaceholder').hidden = true;
      $('upscaleSourceLabel').textContent = `原图 · ${width} × ${height}`;
      $('upscaleFileSubtitle').textContent = `${selected.name} · ${width} × ${height}`;
      clearResult();
      const allowed = scalesFor(width, height);
      const scaleSelect = $('upscaleScale');
      scaleSelect.replaceChildren(...allowed.map((scale) => h('option', { value: String(scale) }, `${scale} 倍`)));
      scaleSelect.value = String(allowed[allowed.length - 1]);
      updateScaleEstimate();
      setInlineStatus($('upscaleStatus'), '可以开始：图片上传到手机，由手机执行超分。', 'success');
    } catch (error) {
      state.upscaleImage = null;
      toast(errorText(error), 'error');
    } finally {
      updateControlStates();
    }
  }

  function updateScaleEstimate() {
    const info = state.upscaleImage;
    const scale = Number($('upscaleScale').value) || 4;
    $('upscaleScaleHint').textContent = info
      ? `输出约 ${info.width * scale} × ${info.height * scale} 像素。模型固定按 4 倍放大，2 倍和 3 倍是在结果上缩小。`
      : '模型固定按 4 倍放大，2 倍和 3 倍是在结果上缩小。';
  }

  function clearResult() {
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

  async function run() {
    if (state.busy || !state.upscaleImage) return;
    const upscaler = selectedUpscaler();
    if (!upscaler) {
      toast('请先在“模型”页下载一个超分模型。', 'error');
      return;
    }
    const info = state.upscaleImage;
    const scale = Number($('upscaleScale').value) || 4;
    const controller = new AbortController();
    state.upscaleController = controller;
    clearResult();
    setBusy('upscale', '正在超分…');
    setInlineStatus($('upscaleStatus'), '正在把图片上传到手机…');
    try {
      const response = await request(`/api/upscale?upscaler=${encodeURIComponent(upscaler.id)}&scale=${scale}`, {
        method: 'POST',
        headers: { 'Content-Type': info.blob.type || 'application/octet-stream' },
        body: info.blob,
        signal: controller.signal
      });
      const blob = await response.blob();
      if (!blob.size) throw new Error('超分服务返回了空图像。');
      const jpeg = blob.type === 'image/jpeg' ? blob : new Blob([blob], { type: 'image/jpeg' });
      state.upscaleResultUrl = URL.createObjectURL(jpeg);
      $('upscaleResult').src = state.upscaleResultUrl;
      $('upscaleResult').hidden = false;
      $('upscaleResultPlaceholder').hidden = true;
      $('downloadUpscale').href = state.upscaleResultUrl;
      $('downloadUpscale').download = `localdream-upscaled-${Date.now()}.jpg`;
      $('downloadUpscale').hidden = false;
      const width = response.headers.get('X-Output-Width');
      const height = response.headers.get('X-Output-Height');
      setInlineStatus($('upscaleStatus'), `超分完成${width && height ? ` · ${width} × ${height}` : ''} · ${(jpeg.size / 1024).toFixed(0)} KiB JPEG`, 'success');
      Notifier.finished('图像超分辨率完成', `${info.name} → ${width || '?'} × ${height || '?'}`);
    } catch (error) {
      if (isAbort(error)) {
        // The request is stopped, but the device may still finish the work.
        setInlineStatus($('upscaleStatus'), '已停止等待结果；手机上的这次超分可能仍在运行。');
      } else {
        setInlineStatus($('upscaleStatus'), `超分失败：${errorText(error)}`, 'error');
        toast(errorText(error), 'error');
      }
    } finally {
      state.upscaleController = null;
      setBusy(null);
      refreshDeviceStatus();
    }
  }

  /** Super-resolution of a picture already in the history, saved as a new entry. */
  function fromHistory(item) {
    const installed = state.catalog ? state.catalog.upscalers : [];
    if (!installed.length) {
      toast('设备上还没有超分模型，请先在“模型”页下载。', 'error');
      return;
    }
    const allowed = scalesFor(item.width, item.height);
    if (!allowed.length) {
      toast(`这张图片为 ${item.width} × ${item.height}，4 倍结果会超出设备可处理的尺寸，无法再超分。`, 'error');
      return;
    }
    const upscalerSelect = h('select', { class: 'select' }, upscalerOptions($('upscalerSelect').value));
    const scaleSelect = scaleField('historyUpscaleScale', allowed, allowed[allowed.length - 1]);
    const estimate = h('p', { class: 'field-hint' });
    const status = h('p', { class: 'inline-status', role: 'status' });
    const update = () => {
      const scale = Number(scaleSelect.value);
      estimate.textContent = `${item.width} × ${item.height} → ${item.width * scale} × ${item.height * scale} 像素。结果会作为新记录保存到历史。`;
    };
    scaleSelect.addEventListener('change', update);
    update();
    const startButton = h('button', { class: 'button primary', type: 'button' }, icon('i-zap'), '开始超分');
    const dismiss = openModal(
      `图像超分辨率 · 历史 #${item.id}`,
      h('div', { class: 'item-body' },
        h('div', { class: 'viewer-media', style: 'min-height:0' }, h('img', { src: item.thumb_url, alt: item.prompt || '历史图片', style: 'max-height:180px' })),
        h('div', { class: 'field' }, h('div', { class: 'field-head' }, h('label', {}, '超分模型')), upscalerSelect),
        h('div', { class: 'field' }, h('div', { class: 'field-head' }, h('label', { for: 'historyUpscaleScale' }, '放大倍率')), scaleSelect, estimate),
        status),
      h('div', { class: 'button-row' },
        h('button', { class: 'button', type: 'button', onclick: () => dismiss() }, '取消'),
        startButton),
      'small');
    startButton.addEventListener('click', async () => {
      if (!upscalerSelect.value) return;
      startButton.disabled = true;
      upscalerSelect.disabled = true;
      scaleSelect.disabled = true;
      setInlineStatus(status, '正在手机上执行超分，大图片需要一些时间…');
      try {
        const result = await fetchJson('/api/history/upscale', jsonOptions({
          id: item.id,
          upscaler_id: upscalerSelect.value,
          scale: Number(scaleSelect.value)
        }));
        dismiss();
        toast(`超分完成，已保存为历史 #${result.id}（${result.width} × ${result.height}）。`, 'success', 9000);
        Notifier.finished('图像超分辨率完成', `历史 #${item.id} → 新记录 #${result.id}`);
        History.reload();
      } catch (error) {
        setInlineStatus(status, `超分失败：${errorText(error)}`, 'error');
        startButton.disabled = false;
        upscalerSelect.disabled = false;
        scaleSelect.disabled = false;
      }
    });
  }

  function init() {
    $('upscaleScale').addEventListener('change', updateScaleEstimate);
  }

  return { init, selectImage, run, fromHistory };
})();
