'use strict';

// The batch queue. Jobs are composed here, uploaded, and handed to the device,
// which runs them in order and stores each result in its history. A single
// generation is the same queue with one job, so closing or reloading this page
// never interrupts it.

const Batch = (() => {
  const MAX_JOBS = 200;
  const LONG_SIDE = 2048;
  const MAX_SEED = 4294967295;
  const POLL_MS = 1000;
  const ULTRAFIX_MIN_EDGE = 1024;
  const ULTRAFIX_MAX_EDGE = 8192;
  const KIND_NAMES = { txt2img: '文生图', img2img: '图生图', inpaint: '局部重绘', ultrafix: 'UltraFix' };
  const QUEUE_NAMES = {
    preparing: '准备中', running: '运行中', resting: '休息中', paused: '已暂停',
    completed: '已完成', cancelled: '已取消'
  };
  const JOB_NAMES = {
    pending: '等待', running: '生成中', done: '完成', failed: '失败', cancelled: '已取消'
  };

  // Jobs waiting to be submitted: { label, blob, previewUrl, width, height,
  // useFormImage, seed, prompt }. A job without a blob of its own uses the
  // form's base image and mask when it has useFormImage set.
  const draft = [];
  const previewUrls = [];
  let status = null;
  let pollTimer = null;
  let polling = false;
  let failures = 0;
  let submitting = false;
  let restTouched = false;
  let shownImage = null;
  let lastCurrent = -1;
  let shownSource = '';

  function draftKind(job) {
    if ($('ultrafixToggle').checked) return 'UltraFix';
    const hasImage = Boolean(job.blob) || (job.useFormImage && Boolean(state.baseImage));
    return hasImage ? KIND_NAMES.img2img : KIND_NAMES.txt2img;
  }

  function ultrafixReady(job) {
    return Boolean(job.blob) && job.width % 8 === 0 && job.height % 8 === 0 &&
      Math.min(job.width, job.height) >= ULTRAFIX_MIN_EDGE && Math.max(job.width, job.height) <= ULTRAFIX_MAX_EDGE;
  }

  // Large pictures are scaled down here: the device needs no more than the
  // model's canvas, and uploads over Wi-Fi stay short.
  async function prepareBatchImage(file) {
    const selected = await imageSelection(file);
    const job = {
      label: selected.name, blob: file, previewUrl: selected.dataUrl,
      width: selected.width, height: selected.height, useFormImage: false, seed: '', prompt: ''
    };
    if (selected.image && (selected.width > LONG_SIDE || selected.height > LONG_SIDE)) {
      const scale = LONG_SIDE / Math.max(selected.width, selected.height);
      // Edges stay multiples of eight, which UltraFix requires of its images.
      const width = Math.max(8, Math.round((selected.width * scale) / 8) * 8);
      const height = Math.max(8, Math.round((selected.height * scale) / 8) * 8);
      const canvas = document.createElement('canvas');
      canvas.width = width;
      canvas.height = height;
      canvas.getContext('2d').drawImage(selected.image, 0, 0, width, height);
      const encoded = await new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.92));
      if (encoded) {
        job.blob = encoded;
        job.previewUrl = URL.createObjectURL(encoded);
        previewUrls.push(job.previewUrl);
        job.width = width;
        job.height = height;
      }
    }
    if (!selected.image) job.width = 0;
    return job;
  }

  // UltraFix wants edges that are multiples of eight; trimming a few pixels
  // to the next smaller multiple is invisible in the result.
  async function cropToUltrafixGrid(job) {
    if (!job.blob || (job.width % 8 === 0 && job.height % 8 === 0)) return;
    const width = Math.floor(job.width / 8) * 8;
    const height = Math.floor(job.height / 8) * 8;
    if (width < ULTRAFIX_MIN_EDGE || height < ULTRAFIX_MIN_EDGE) return;
    const source = await decodeImage(job.previewUrl);
    const canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    canvas.getContext('2d').drawImage(source, 0, 0, width, height);
    const encoded = await new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.95));
    if (!encoded) return;
    job.blob = encoded;
    job.width = width;
    job.height = height;
    job.previewUrl = URL.createObjectURL(encoded);
    previewUrls.push(job.previewUrl);
  }

  function draftRow(job, index) {
    const thumb = job.previewUrl
      ? h('img', { class: 'thumb small', src: job.previewUrl, alt: '' })
      : h('div', { class: 'thumb-slot small' }, icon(job.useFormImage ? 'i-image' : 'i-spark'));
    const ultrafix = $('ultrafixToggle').checked;
    const move = (delta) => {
      const target = index + delta;
      if (target < 0 || target >= draft.length) return;
      draft.splice(index, 1);
      draft.splice(target, 0, job);
      renderDraft();
    };
    return h('div', { class: 'job-row editable' },
      thumb,
      h('div', { class: 'job-main' },
        h('div', { class: 'job-title' },
          h('span', { class: 'name', text: `${index + 1}. ${job.label}` }),
          h('span', { class: 'badge', text: draftKind(job) }),
          ultrafix && !ultrafixReady(job) ? h('span', { class: 'badge bad', text: job.blob ? '图片尺寸不满足 UltraFix 要求' : '缺少图片' }) : null),
        h('input', {
          class: 'input', type: 'text', value: job.prompt, 'aria-label': `${job.label} 的提示词`,
          placeholder: '提示词（留空使用上方提示词）', oninput: (event) => { job.prompt = event.target.value; }
        }),
        h('input', {
          class: 'input seed', type: 'number', min: '0', max: String(MAX_SEED), step: '1', value: job.seed,
          'aria-label': `${job.label} 的种子`, placeholder: '种子（留空随机）',
          oninput: (event) => { job.seed = event.target.value; }
        })),
      h('div', { class: 'button-row' },
        h('button', { class: 'button small icon-only ghost', type: 'button', title: '上移', onclick: () => move(-1) }, icon('i-up')),
        h('button', { class: 'button small icon-only ghost', type: 'button', title: '下移', onclick: () => move(1) }, icon('i-down')),
        h('button', { class: 'button small icon-only danger', type: 'button', title: `移除 ${job.label}`, onclick: () => { draft.splice(index, 1); renderDraft(); } }, icon('i-x'))));
  }

  function renderDraft() {
    $('draftList').replaceChildren(...draft.map(draftRow));
    $('draftCount').textContent = draft.length
      ? `待提交 ${draft.length} 个任务${draft.length >= MAX_JOBS ? '（已达上限）' : ''}`
      : '队列还是空的：加入重复任务或一组图片。';
    $('startQueue').disabled = Boolean(state.busy) || submitting || draft.length === 0;
  }

  async function addImages(files) {
    for (const file of files) {
      if (draft.length >= MAX_JOBS) {
        toast(`一个队列最多 ${MAX_JOBS} 个任务。`, 'error');
        break;
      }
      try {
        draft.push(await prepareBatchImage(file));
      } catch (error) {
        toast(errorText(error), 'error');
      }
    }
    renderDraft();
    $('batchImagesInput').value = '';
  }

  function clearDraft() {
    draft.length = 0;
    renderDraft();
  }

  function resolveSeed(job, index, formSeed) {
    const text = String(job.seed || '').trim();
    if (text !== '') {
      const value = Number(text);
      if (!Number.isInteger(value) || value < 0 || value > MAX_SEED) throw new Error(`“${job.label}”的种子需为 0 到 ${MAX_SEED} 之间的整数。`);
      return value;
    }
    // A fixed seed on the form counts up per job, so a repeated run still
    // gives different pictures instead of the same one twice.
    return formSeed === null ? null : (formSeed + index) % (MAX_SEED + 1);
  }

  /** Submits [jobs]; [options] holds ultrafix, restSeconds and whether to clear the draft. */
  async function start(jobs, options) {
    const params = readGenerationParams();
    if (!params || state.busy) return;
    const ultrafix = Boolean(options.ultrafix);
    if (ultrafix) {
      try {
        for (const job of jobs) await cropToUltrafixGrid(job);
      } catch (error) {
        // Left as it was; the check below says which picture does not qualify.
      }
      renderDraft();
    }
    if (ultrafix && jobs.some((job) => !ultrafixReady(job))) {
      toast('UltraFix 需要每张图片的长边不超过 8192、短边不小于 1024，且宽高为 8 的倍数。', 'error');
      return;
    }
    const restSeconds = Number(options.restSeconds);
    if (!Number.isInteger(restSeconds) || restSeconds < 0 || restSeconds > 3600) {
      toast('任务间隔需为 0 到 3600 之间的整数秒。', 'error');
      return;
    }
    submitting = true;
    setBusy('queue', ultrafix ? '正在提交 UltraFix 队列…' : '正在提交生成队列…');
    try {
      const uploads = new Map();
      const upload = async (blob, name) => {
        if (uploads.has(blob)) return uploads.get(blob);
        const response = await request(`/api/batch/image?name=${encodeURIComponent(name)}`, {
          method: 'POST',
          headers: { 'Content-Type': blob.type || 'application/octet-stream' },
          body: blob
        });
        const id = (await response.json()).id;
        if (!id) throw new Error(`设备没有接受图片“${name}”。`);
        uploads.set(blob, id);
        return id;
      };
      const references = [];
      for (const image of state.referenceImages) references.push(await upload(image.blob, image.name));
      // The form's pictures are read once, so later edits cannot change a job.
      const formImage = state.baseImage ? await upload(state.baseImage.blob, state.baseImage.name) : null;
      const formMask = state.maskImage && state.baseImage ? await upload(state.maskImage.blob, state.maskImage.name) : null;
      const payloadJobs = [];
      for (const [index, job] of jobs.entries()) {
        const image = job.blob ? await upload(job.blob, job.label) : (job.useFormImage ? formImage : null);
        const mask = !job.blob && job.useFormImage ? formMask : null;
        if (ultrafix && !image) throw new Error(`“${job.label}”没有图片，无法进行 UltraFix。`);
        const prompt = job.prompt && job.prompt.trim() ? job.prompt.trim() : null;
        payloadJobs.push({ label: job.label, image, mask, seed: resolveSeed(job, index, params.seed), prompt });
      }
      const payload = {
        model_id: params.model.id,
        width: params.width,
        height: params.height,
        steps: params.steps,
        cfg: params.cfg,
        scheduler: params.scheduler,
        denoise: params.denoise,
        aspect_ratio: params.aspectRatio,
        use_opencl: params.useOpenCl,
        rest_seconds: restSeconds,
        prompt: params.prompt,
        negative_prompt: params.negativePrompt,
        references,
        ultrafix,
        jobs: payloadJobs
      };
      if (ultrafix) {
        payload.prompt = $('ultrafixPrompt').value.trim() || 'masterpiece, best quality, 4k resolution';
        payload.ultrafix_steps = Number($('ultrafixSteps').value);
        payload.ultrafix_denoise_steps = Number($('ultrafixDenoise').value);
      }
      status = await fetchJson('/api/batch', jsonOptions(payload));
      shownImage = null;
      lastCurrent = -1;
      shownSource = '';
      if (options.clearDraft) clearDraft();
      render();
      startPolling();
      toast(`已把 ${payloadJobs.length} 个任务交给设备。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
      setBusy(null);
    } finally {
      submitting = false;
    }
  }

  async function runFromForm() {
    if (!readGenerationParams()) return;
    if (draft.length && !(await confirmDialog('只生成一张？', '待提交的队列不会包含在这次生成中。', '只生成一张'))) return;
    start([{ label: '单张生成', blob: null, useFormImage: true, seed: '', prompt: '' }], {
      ultrafix: false, restSeconds: 0, clearDraft: false
    });
  }

  async function command(path) {
    try {
      status = await fetchJson(path, jsonOptions({}));
      render();
      if (status && status.active) startPolling();
    } catch (error) {
      toast(errorText(error), 'error');
      refresh();
    }
  }

  function stopPolling() {
    if (pollTimer) window.clearInterval(pollTimer);
    pollTimer = null;
  }

  function startPolling() {
    if (pollTimer) return;
    pollTimer = window.setInterval(poll, POLL_MS);
    poll();
  }

  async function poll() {
    if (polling) return;
    polling = true;
    try {
      const before = status ? status.state : null;
      status = await fetchJson('/api/batch');
      failures = 0;
      render();
      if (status.active) {
        startPolling();
      } else {
        stopPolling();
        if (state.busy === 'queue') setBusy(null);
        if (before && before !== status.state) announce(status);
      }
    } catch (error) {
      failures += 1;
      if (failures >= 8) {
        // Say so and stop asking; the queue itself keeps running on the device.
        stopPolling();
        toast(`无法读取队列状态：${errorText(error)}。队列可能仍在设备上运行，重新进入本页可再次跟踪。`, 'error', 12000);
      }
    } finally {
      polling = false;
    }
  }

  function announce(queue) {
    if (queue.state === 'completed') {
      toast(`队列完成：成功 ${queue.done} 个${queue.failed ? `，失败 ${queue.failed} 个` : ''}。结果已保存到历史。`, queue.failed ? 'info' : 'success', 7000);
    } else if (queue.state === 'cancelled') {
      toast(`队列已取消：完成了 ${queue.done} 个任务。`, 'info');
    }
    refreshDeviceStatus();
  }

  async function refresh() {
    try {
      const before = status ? status.state : null;
      status = await fetchJson('/api/batch');
      failures = 0;
      render();
      if (status.active) {
        if (!state.busy) setBusy('queue', '队列运行中');
        startPolling();
      } else if (state.busy === 'queue') {
        setBusy(null);
      }
      if (before && before !== status.state && !status.active) announce(status);
    } catch (error) {
      // The status is optional: the create view works without it until a queue is submitted.
    }
  }

  function statusText(queue, current) {
    if (queue.state === 'preparing') return '正在让设备准备模型…';
    if (queue.state === 'paused') return '已暂停：当前任务完成后不再开始新任务。';
    if (queue.state === 'resting') return `任务间隔：休息 ${queue.rest_remaining} 秒后开始下一个任务。`;
    if (queue.state === 'completed') return queue.message ? `队列未能运行：${queue.message}` : `队列完成：成功 ${queue.done} 个${queue.failed ? `，失败 ${queue.failed} 个` : ''}。`;
    if (queue.state === 'cancelled') return `队列已取消：完成了 ${queue.done} 个任务。`;
    if (current && current.total_steps > 0) return `正在生成第 ${queue.current + 1} 个任务 · 第 ${current.step} / ${current.total_steps} 步`;
    return '请求已发送，等待首个扩散步骤…';
  }

  function resultButton(job, index) {
    const button = h('button', { class: 'result-thumb', type: 'button', title: `${index + 1}. ${job.label}`, 'aria-label': `查看第 ${index + 1} 个结果` },
      h('img', { src: job.thumb_url, alt: job.label }),
      h('span', { text: String(index + 1) }));
    button.addEventListener('click', () => showResult(job));
    return button;
  }

  function showResult(job) {
    shownImage = { src: job.image_url, label: job.label, meta: `种子 ${job.seed_out} · ${job.width} × ${job.height}` };
    render();
  }

  function queueJobRow(job, index, queue) {
    const thumb = job.status === 'done'
      ? h('img', { class: 'thumb small', src: job.thumb_url, alt: '', style: 'cursor:zoom-in', onclick: () => showResult(job) })
      : h('div', { class: 'thumb-slot small' }, icon(job.has_image ? 'i-image' : 'i-spark'));
    const side = [];
    if (job.status === 'running') {
      side.push(h('span', { class: 'job-time', text: job.total_steps ? `${job.step}/${job.total_steps} 步` : '生成中' }));
    } else if (job.status === 'done') {
      side.push(h('span', { class: 'job-time', text: formatDuration(job.duration_ms) }));
      side.push(h('a', { class: 'button small icon-only ghost', href: job.image_url, download: `localdream-${job.history_id}.png`, title: '下载原图' }, icon('i-download')));
    } else if (job.status === 'pending' && queue.active) {
      side.push(h('button', { class: 'button small icon-only ghost', type: 'button', 'data-allow-busy': '', title: '从队列移除', onclick: () => command(`/api/batch/remove?index=${index}`) }, icon('i-x')));
    }
    const progress = job.status === 'running' && job.progress > 0
      ? h('div', { class: 'job-progress' }, h('div', { style: `width:${Math.round(job.progress * 100)}%` }))
      : null;
    return h('div', { class: `job-row${job.status === 'running' ? ' current' : ''}` },
      thumb,
      h('div', { class: 'job-main' },
        h('div', { class: 'job-title' },
          h('span', { class: 'name', text: `${index + 1}. ${job.label}` }),
          h('span', { class: 'badge', text: KIND_NAMES[job.kind] || job.kind }),
          job.seed === null || job.seed === undefined ? null : h('span', { class: 'badge', text: `种子 ${job.seed}` }),
          h('span', { class: `state-pill`, 'data-state': job.status, text: JOB_NAMES[job.status] || job.status })),
        progress,
        job.error ? h('div', { class: 'job-error', text: job.error, title: job.error }) : null,
        job.prompt ? h('div', { class: 'job-sub prompt', text: job.prompt }) : null),
      h('div', { class: 'job-side' }, side));
  }

  function render() {
    const queue = status;
    const hasQueue = Boolean(queue && Array.isArray(queue.jobs) && queue.jobs.length);
    $('queueRunPanel').hidden = !hasQueue;
    if (!hasQueue) return;
    const active = queue.active;
    const current = queue.current >= 0 ? queue.jobs[queue.current] : null;
    const retryable = queue.jobs.some((job) => job.status === 'failed' || job.status === 'cancelled');

    const pill = $('queueStatePill');
    pill.textContent = QUEUE_NAMES[queue.state] || translatedState(queue.state);
    pill.dataset.state = queue.state;
    $('queueSummary').textContent = `${queue.model_name || queue.model_id} · ${queue.done}/${queue.total} 已完成${queue.failed ? ` · ${queue.failed} 个失败` : ''}`;
    $('queueRestText').textContent = queue.state === 'resting' ? `休息 ${queue.rest_remaining} 秒` : '';
    $('queuePause').hidden = !active || queue.paused;
    $('queueResume').hidden = !queue.paused;
    $('queueSkipRest').hidden = queue.state !== 'resting';
    $('queueCancel').hidden = !active;
    $('queueRetry').hidden = active || !retryable;
    $('queueMessage').hidden = !queue.message;
    $('queueMessage').textContent = queue.message || '';

    const overall = queue.total ? (queue.finished + (current && current.status === 'running' ? current.progress : 0)) / queue.total : 0;
    $('queueProgressBar').style.width = `${Math.min(100, overall * 100)}%`;
    $('queuePercent').textContent = `${Math.round(Math.min(1, overall) * 100)}%`;
    $('queueStatus').textContent = statusText(queue, current);

    if (queue.current !== lastCurrent) {
      // A new job started: follow it instead of a result the user picked earlier.
      shownImage = null;
      lastCurrent = queue.current;
    }
    const latest = queue.jobs.filter((job) => job.status === 'done').pop();
    const source = current && current.status === 'running' && queue.preview
      ? queue.preview
      : (shownImage ? shownImage.src : (latest ? latest.image_url : null));
    if (source && source !== shownSource) {
      shownSource = source;
      $('queuePreview').src = source;
      $('queuePreview').hidden = false;
      $('queuePlaceholder').hidden = true;
    } else if (!source) {
      shownSource = '';
      $('queuePreview').hidden = true;
      $('queuePreview').removeAttribute('src');
      $('queuePlaceholder').hidden = false;
    }
    const done = queue.jobs.filter((job) => job.status === 'done');
    $('queueResults').replaceChildren(...(done.length ? done.map(resultButton) : [h('div', { class: 'result-placeholder', text: '完成的任务会显示在这里' })]));
    $('queueJobList').replaceChildren(...queue.jobs.map((job, index) => queueJobRow(job, index, queue)));
    if (state.busy === 'queue') setActivity(queue.state === 'resting' ? `队列休息中 ${queue.rest_remaining}s` : `队列 ${queue.done}/${queue.total}`);
  }

  onBusy(() => {
    // Only the queue buttons carry data-allow-busy; starting another queue waits.
    $('startQueue').disabled = Boolean(state.busy) || submitting || draft.length === 0;
  });

  onCatalog((catalog) => {
    const model = selectedModel();
    const ultrafix = Boolean(catalog && catalog.use_img2img && model && model.is_sdxl);
    $('ultrafixField').hidden = !ultrafix;
    if (!ultrafix) {
      $('ultrafixToggle').checked = false;
      $('ultrafixFields').hidden = true;
    }
    $('batchImagesInput').disabled = !catalog || !catalog.use_img2img;
    $('queueComposer').hidden = !catalog || catalog.models.length === 0;
    renderDraft();
  });

  function init() {
    renderDraft();
    $('addRepeat').addEventListener('click', () => {
      const count = Math.min(MAX_JOBS - draft.length, Math.max(1, Math.round(Number($('repeatCount').value) || 1)));
      if (count <= 0) {
        toast(`一个队列最多 ${MAX_JOBS} 个任务。`, 'error');
        return;
      }
      for (let index = 0; index < count; index += 1) {
        draft.push({ label: `重复 ${draft.length + 1}`, blob: null, previewUrl: null, useFormImage: true, seed: '', prompt: '' });
      }
      renderDraft();
    });
    $('batchImagesInput').addEventListener('change', (event) => {
      addImages(Array.from(event.target.files));
    });
    $('startQueue').addEventListener('click', () => {
      if (!draft.length) return;
      start(draft.slice(), {
        ultrafix: $('ultrafixToggle').checked,
        restSeconds: Number($('restSeconds').value),
        clearDraft: true
      });
    });
    $('clearDraft').addEventListener('click', clearDraft);
    $('ultrafixToggle').addEventListener('change', () => {
      $('ultrafixFields').hidden = !$('ultrafixToggle').checked;
      renderDraft();
    });
    // The interval is a device setting, shared with batch runs started on the phone.
    $('restSeconds').addEventListener('change', async () => {
      restTouched = true;
      const seconds = Number($('restSeconds').value);
      if (!Number.isInteger(seconds) || seconds < 0 || seconds > 3600) {
        toast('任务间隔需为 0 到 3600 之间的整数秒。', 'error');
        return;
      }
      try {
        await fetchJson('/api/settings', jsonOptions({ batch_rest_seconds: seconds }));
      } catch (error) {
        toast(`无法保存任务间隔：${errorText(error)}`, 'error');
      }
    });
    $('queuePause').addEventListener('click', () => command('/api/batch/pause'));
    $('queueResume').addEventListener('click', () => command('/api/batch/resume'));
    $('queueSkipRest').addEventListener('click', () => command('/api/batch/skip_rest'));
    $('queueCancel').addEventListener('click', async () => {
      if (await confirmDialog('取消队列？', '正在生成的任务会被中断，之后不再开始新任务。已完成的结果保留在历史中。', '取消队列', true)) {
        command('/api/batch/cancel');
      }
    });
    $('queueRetry').addEventListener('click', () => command('/api/batch/retry'));
    window.addEventListener('beforeunload', () => { if (pollTimer) window.clearInterval(pollTimer); });
    fetchJson('/api/settings').then((settings) => {
      if (!restTouched && settings && settings.features) $('restSeconds').value = settings.features.batch_rest_seconds || 0;
    }).catch(() => { /* The interval keeps its default until it can be read. */ });
    refresh();
  }

  return { init, refresh, runFromForm };
})();
