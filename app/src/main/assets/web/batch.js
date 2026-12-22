'use strict';

// A batch is a list of tasks. One task is one generation: the model and the
// sampling parameters come from the form above, while each task carries its
// own pictures (a base image, a mask and any number of reference images) and
// may override the prompt and the seed. The device runs the tasks in order and
// stores every result in its history, so closing this page never interrupts a
// batch. A single generation is the same queue with one task.

/** Real pace of the current task, from its elapsed time and completed steps. */
function taskPaceText(job) {
  const step = Number(job && job.step);
  const total = Number(job && job.total_steps);
  const elapsed = Number(job && job.elapsed_ms);
  if (!job || !Number.isFinite(step) || step <= 0 || !Number.isFinite(total) || total <= step ||
      !Number.isFinite(elapsed) || elapsed <= 0) return '';
  const seconds = elapsed / 1000 / step;
  const pace = `${seconds < 1 ? seconds.toFixed(2) : seconds.toFixed(1)} 秒/步`;
  const remaining = formatDuration(seconds * (total - step) * 1000);
  return ` · ${pace} · 预计剩余 ${remaining}`;
}

/**
 * Only an active batch takes over the top of the page. At idle the device card
 * stays beside the form and a finished batch remains in its composer card, so
 * starting a new one does not require scrolling past the old result.
 */
function prioritizeLiveStatus(active) {
  const dashboard = $('statusDashboard');
  const queue = $('queueRunPanel');
  const device = document.querySelector('[aria-labelledby="deviceTitle"]');
  if (active) {
    dashboard.hidden = false;
    dashboard.classList.add('has-queue');
    if (queue.parentElement !== dashboard) dashboard.append(queue);
    if (device.parentElement !== dashboard) dashboard.append(device);
  } else {
    if (queue.parentElement !== $('queueHome')) $('queueHome').append(queue);
    if (device.parentElement !== $('deviceHome')) $('deviceHome').append(device);
    dashboard.classList.remove('has-queue');
    dashboard.hidden = true;
  }
}

const Batch = (() => {
  const MAX_JOBS = 200;
  const MAX_PICTURES = 16;
  const LONG_SIDE = 2048;
  const MAX_SEED = 4294967295;
  const POLL_MS = 1000;
  const ULTRAFIX_MIN_EDGE = 1024;
  const ULTRAFIX_MAX_EDGE = 8192;
  const KIND_NAMES = { txt2img: '文生图', img2img: '图生图', inpaint: '局部重绘', edit: '参考编辑', ultrafix: 'UltraFix' };
  const QUEUE_NAMES = {
    preparing: '准备中', running: '运行中', resting: '休息中', paused: '已暂停',
    completed: '已完成', cancelled: '已取消'
  };
  const JOB_NAMES = {
    pending: '等待', running: '生成中', done: '完成', failed: '失败', cancelled: '已取消'
  };
  const ROLE_NAMES = { base: '基础图', mask: '遮罩', ref: '参考图' };

  // A picture: { blob, previewUrl, name, width, height }. A task:
  // { key, label, base, mask, refs: [picture], prompt, negative, seed, open }.
  // An empty prompt or seed means "whatever the form says when it starts".
  const tasks = [];
  let taskSequence = 0;
  let status = null;
  let pollTimer = null;
  let polling = false;
  let failures = 0;
  let submitting = false;
  let restTouched = false;
  let shownImage = null;
  let lastCurrent = -1;
  let shownSource = '';

  /** One picture object per blob, so a task and the form share uploads. */
  function pictureOf(selection) {
    return {
      blob: selection.blob,
      previewUrl: selection.dataUrl,
      name: selection.name,
      width: selection.width,
      height: selection.height
    };
  }

  /** A task that uses everything currently selected on the form. */
  function taskFromForm(label) {
    return {
      key: `task-${++taskSequence}`,
      label,
      base: state.baseImage ? pictureOf(state.baseImage) : null,
      mask: state.maskImage ? pictureOf(state.maskImage) : null,
      refs: state.referenceImages.map(pictureOf),
      prompt: '',
      negative: '',
      seed: '',
      open: false
    };
  }

  function picturesOf(task) {
    return [task.base, task.mask].filter(Boolean).concat(task.refs);
  }

  /**
   * A task whose base picture is one already kept in the phone's library: it
   * is staged there, so nothing is uploaded again. [picture.imageUrl] is the
   * kept file, [picture.previewUrl] only its thumbnail.
   */
  function taskFromLibrary(item) {
    const task = taskFromForm(item.name);
    task.base = {
      libraryId: item.id, name: item.name, width: item.width, height: item.height,
      previewUrl: item.thumb_url, imageUrl: item.image_url
    };
    return task;
  }

  // The full-size file of a library picture, for work on its pixels.
  async function fullSizeUrl(picture) {
    const blob = await (await request(picture.imageUrl)).blob();
    return URL.createObjectURL(blob);
  }

  function taskKind(task) {
    if ($('ultrafixToggle').checked) return KIND_NAMES.ultrafix;
    if (task.mask) return KIND_NAMES.inpaint;
    if (task.base) return KIND_NAMES.img2img;
    if (task.refs.length) return KIND_NAMES.edit;
    return KIND_NAMES.txt2img;
  }

  function ultrafixProblem(task) {
    if (!$('ultrafixToggle').checked) return null;
    if (!task.base) return '缺少图片';
    const { width, height } = task.base;
    if (!width || !height) return '无法读取图片尺寸';
    if (width % 8 !== 0 || height % 8 !== 0) return '宽高需为 8 的倍数（开始时自动裁齐）';
    if (Math.min(width, height) < ULTRAFIX_MIN_EDGE || Math.max(width, height) > ULTRAFIX_MAX_EDGE) return '尺寸不满足 UltraFix 要求';
    return null;
  }

  // Large pictures are scaled down here: the device needs no more than the
  // model's canvas, and uploads over Wi-Fi stay short.
  async function prepareImage(file) {
    const selected = await imageSelection(file);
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
        return { blob: encoded, previewUrl: await readBlobAsDataUrl(encoded), name: selected.name, width, height };
      }
    }
    return pictureOf(selected);
  }

  // UltraFix wants edges that are multiples of eight; trimming a few pixels
  // to the next smaller multiple is invisible in the result.
  async function cropToUltrafixGrid(task) {
    const picture = task.base;
    if (!picture || !picture.width || (picture.width % 8 === 0 && picture.height % 8 === 0)) return;
    const width = Math.floor(picture.width / 8) * 8;
    const height = Math.floor(picture.height / 8) * 8;
    if (width < ULTRAFIX_MIN_EDGE || height < ULTRAFIX_MIN_EDGE) return;
    // The preview of a library picture is only a thumbnail; crop the real file.
    const source = await decodeImage(picture.libraryId ? await fullSizeUrl(picture) : picture.previewUrl);
    const canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    canvas.getContext('2d').drawImage(source, 0, 0, width, height);
    const encoded = await new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.95));
    if (!encoded) return;
    task.base = { blob: encoded, previewUrl: await readBlobAsDataUrl(encoded), name: picture.name, width, height };
  }

  function pictureChip(task, role, picture, index) {
    return h('span', { class: 'picture-chip', title: `${ROLE_NAMES[role]}：${picture.name}` },
      h('img', { src: picture.previewUrl, alt: ROLE_NAMES[role] }),
      h('span', { class: 'picture-role', text: ROLE_NAMES[role] }),
      h('button', {
        class: 'picture-remove', type: 'button', 'aria-label': `移除${ROLE_NAMES[role]} ${picture.name}`, disabled: Boolean(state.busy),
        onclick: (event) => {
          event.stopPropagation();
          if (role === 'base') task.base = null;
          else if (role === 'mask') task.mask = null;
          else task.refs.splice(index, 1);
          renderDraft();
        }
      }, '×'));
  }

  function addPictureButton(task, role) {
    const label = role === 'ref' ? '添加参考图' : (role === 'base' ? '设置基础图' : '设置遮罩');
    return h('label', { class: 'button small ghost picture-add' },
      h('input', {
        class: 'file-input', type: 'file', accept: 'image/png,image/jpeg', multiple: role === 'ref',
        disabled: Boolean(state.busy),
        onchange: async (event) => {
          const files = Array.from(event.target.files || []);
          event.target.value = '';
          for (const file of files) {
            try {
              const picture = await prepareImage(file);
              if (role === 'ref') task.refs.push(picture);
              else task[role] = picture;
            } catch (error) {
              toast(errorText(error), 'error');
            }
          }
          renderDraft();
        }
      }),
      icon('i-plus'), label);
  }

  function taskEditor(task) {
    if (!task.open) return null;
    return h('div', { class: 'task-editor' },
      h('div', { class: 'field' },
        h('div', { class: 'field-head' }, h('span', { class: 'label' }, '这个任务的图片'), h('span', { class: 'field-hint' }, `最多 ${MAX_PICTURES} 张；参考图用于支持多图编辑的模型`)),
        h('div', { class: 'picture-grid' },
          picturesOf(task).map((picture) => {
            const role = picture === task.base ? 'base' : (picture === task.mask ? 'mask' : 'ref');
            return pictureChip(task, role, picture, task.refs.indexOf(picture));
          }),
          h('div', { class: 'button-row' },
            addPictureButton(task, 'base'),
            addPictureButton(task, 'mask'),
            addPictureButton(task, 'ref')))),
      h('div', { class: 'field' },
        h('div', { class: 'field-head' }, h('span', { class: 'label' }, '提示词'), h('span', { class: 'field-hint' }, '留空则使用上方表单的提示词')),
        h('textarea', { class: 'textarea', rows: 2, placeholder: '留空使用共用提示词', value: task.prompt, disabled: Boolean(state.busy), oninput: (event) => { task.prompt = event.target.value; } })),
      h('div', { class: 'field' },
        h('div', { class: 'field-head' }, h('span', { class: 'label' }, '负向提示词'), h('span', { class: 'field-hint' }, '留空则共用')),
        h('input', { class: 'input', type: 'text', value: task.negative, placeholder: '留空使用共用负向提示词', disabled: Boolean(state.busy), oninput: (event) => { task.negative = event.target.value; } })),
      h('div', { class: 'field' },
        h('div', { class: 'field-head' }, h('span', { class: 'label' }, '随机种子'), h('span', { class: 'field-hint' }, '留空：表单固定种子时逐张 +1，否则随机')),
        h('input', { class: 'input', type: 'number', min: '0', max: String(MAX_SEED), step: '1', value: task.seed, placeholder: '自动', disabled: Boolean(state.busy), oninput: (event) => { task.seed = event.target.value; } })));
  }

  function taskRow(task, index) {
    const move = (delta) => {
      const target = index + delta;
      if (target < 0 || target >= tasks.length) return;
      tasks.splice(index, 1);
      tasks.splice(target, 0, task);
      renderDraft();
    };
    const summary = [
      taskKind(task),
      `${picturesOf(task).length} 张图`,
      task.prompt.trim() ? '自己的提示词' : '共用提示词',
      String(task.seed).trim() ? `种子 ${task.seed}` : '自动种子'
    ];
    const problem = ultrafixProblem(task);
    const head = h('div', {
      class: `task-head${task.open ? ' open' : ''}`, role: 'button', tabindex: '0',
      'aria-expanded': task.open ? 'true' : 'false',
      onclick: () => { task.open = !task.open; renderDraft(); },
      onkeydown: (event) => {
        if (event.key === 'Enter' || event.key === ' ') {
          event.preventDefault();
          task.open = !task.open;
          renderDraft();
        }
      }
    },
      h('div', { class: 'picture-strip' },
        picturesOf(task).length
          ? picturesOf(task).map((picture) => h('img', { class: 'thumb small', src: picture.previewUrl, alt: picture.name, title: picture.name }))
          : h('div', { class: 'thumb-slot small' }, icon('i-spark'))),
      h('div', { class: 'job-main' },
        h('div', { class: 'job-title' },
          h('span', { class: 'name', text: `${index + 1}. ${task.label}` }),
          problem ? h('span', { class: 'badge bad', text: problem }) : null),
        h('div', { class: 'job-sub', text: summary.join(' · ') }),
        task.prompt.trim() ? h('div', { class: 'job-sub prompt', text: task.prompt.trim() }) : null),
      h('div', { class: 'button-row', onclick: (event) => event.stopPropagation() },
        h('button', { class: 'button small icon-only ghost', type: 'button', title: '上移', disabled: Boolean(state.busy), onclick: () => move(-1) }, icon('i-up')),
        h('button', { class: 'button small icon-only ghost', type: 'button', title: '下移', disabled: Boolean(state.busy), onclick: () => move(1) }, icon('i-down')),
        h('button', { class: 'button small icon-only danger', type: 'button', title: `移除 ${task.label}`, disabled: Boolean(state.busy), onclick: () => { tasks.splice(index, 1); renderDraft(); } }, icon('i-x'))));
    return h('div', { class: `task${task.open ? ' open' : ''}` }, head, taskEditor(task));
  }

  function renderDraft() {
    $('draftList').replaceChildren(...tasks.map(taskRow));
    $('draftCount').textContent = tasks.length
      ? `${tasks.length} 个任务待执行${tasks.length >= MAX_JOBS ? '（已达上限）' : ''}`
      : '还没有任务。用上面三种方式加入，或直接在上方点“开始生成”只生成一张。';
    $('startQueue').disabled = Boolean(state.busy) || submitting || tasks.length === 0;
    $('startQueue').replaceChildren(icon('i-play'), tasks.length ? `开始执行 ${tasks.length} 个任务` : '开始执行任务');
    // The single-image button must not look like it would run the task list.
    $('generateButton').replaceChildren(icon('i-spark'), tasks.length ? '只按当前设置生成 1 张' : '开始生成');
  }

  function addTask(task) {
    if (tasks.length >= MAX_JOBS) {
      toast(`一次最多 ${MAX_JOBS} 个任务。`, 'error');
      return false;
    }
    tasks.push(task);
    renderDraft();
    return true;
  }

  function addFromForm(repeat) {
    const count = Math.min(MAX_JOBS - tasks.length, Math.max(1, repeat));
    for (let index = 0; index < count; index += 1) {
      addTask(taskFromForm(repeat > 1 ? `重复 ${tasks.length + 1}` : `任务 ${tasks.length + 1}`));
    }
  }

  async function addImages(files) {
    for (const file of files) {
      if (tasks.length >= MAX_JOBS) {
        toast(`一次最多 ${MAX_JOBS} 个任务。`, 'error');
        break;
      }
      try {
        const task = taskFromForm(file.name);
        task.base = await prepareImage(file);
        addTask(task);
      } catch (error) {
        toast(errorText(error), 'error');
      }
    }
    $('batchImagesInput').value = '';
  }

  /** Adds pictures kept in the phone's library, one task each, in the order picked. */
  async function addFromLibrary() {
    if (state.busy || submitting) return;
    const chosen = await Inputs.pick({ title: '从素材库选择图片', confirmLabel: '加入任务' });
    let added = 0;
    for (const item of chosen) {
      if (!addTask(taskFromLibrary(item))) break;
      added += 1;
    }
    if (added) toast(`已从素材库加入 ${added} 个任务，不需要重新上传。`, 'success');
  }

  function clearDraft() {
    tasks.length = 0;
    renderDraft();
  }

  function resolveSeed(task, index, formSeed) {
    const text = String(task.seed || '').trim();
    if (text !== '') {
      const value = Number(text);
      if (!Number.isInteger(value) || value < 0 || value > MAX_SEED) throw new Error(`“${task.label}”的种子需为 0 到 ${MAX_SEED} 之间的整数。`);
      return value;
    }
    // A fixed seed on the form counts up per task, so a repeated run still
    // gives different pictures instead of the same one twice.
    return formSeed === null ? null : (formSeed + index) % (MAX_SEED + 1);
  }

  /** Submits [jobs] (task objects); [options] holds ultrafix, restSeconds and clearDraft. */
  async function start(jobs, options) {
    const params = readGenerationParams();
    if (!params || state.busy || submitting) return;
    const ultrafix = Boolean(options.ultrafix);
    if (ultrafix) {
      try {
        for (const task of jobs) await cropToUltrafixGrid(task);
      } catch (error) {
        // Left as it was; the check below says which picture does not qualify.
      }
      renderDraft();
      const bad = jobs.map(ultrafixProblem).find(Boolean);
      if (bad) {
        toast(`UltraFix 无法开始：${bad}。需要长边不超过 8192、短边不小于 1024。`, 'error');
        return;
      }
    }
    const restSeconds = Number(options.restSeconds);
    if (!Number.isInteger(restSeconds) || restSeconds < 0 || restSeconds > 3600) {
      toast('任务间隔需为 0 到 3600 之间的整数秒。', 'error');
      return;
    }
    await saveParamsForGeneration(params, jobs.length);
    Notifier.arm();
    submitting = true;
    setBusy('queue', ultrafix ? '正在提交 UltraFix 任务…' : '正在提交生成任务…');
    try {
      const uploads = new Map();
      const upload = async (picture) => {
        if (!picture) return null;
        const key = picture.blob || `library:${picture.libraryId}`;
        if (uploads.has(key)) return uploads.get(key);
        // A picture kept in the library is staged on the device itself.
        const response = picture.libraryId
          ? await request(`/api/batch/image?from=${picture.libraryId}`, { method: 'POST', body: '' })
          : await request(`/api/batch/image?name=${encodeURIComponent(picture.name)}`, {
            method: 'POST',
            headers: { 'Content-Type': picture.blob.type || 'application/octet-stream' },
            body: picture.blob
          });
        const id = (await response.json()).id;
        if (!id) throw new Error(`设备没有接受图片“${picture.name}”。`);
        uploads.set(key, id);
        return id;
      };
      const payloadJobs = [];
      for (const [index, task] of jobs.entries()) {
        if (picturesOf(task).length > MAX_PICTURES) throw new Error(`“${task.label}”带有超过 ${MAX_PICTURES} 张图片。`);
        const image = await upload(task.base);
        if (ultrafix && !image) throw new Error(`“${task.label}”没有图片，无法进行 UltraFix。`);
        payloadJobs.push({
          label: task.label,
          image,
          mask: await upload(task.mask),
          reference_images: await Promise.all(task.refs.map(upload)),
          seed: resolveSeed(task, index, params.seed),
          prompt: task.prompt.trim() || null,
          negative_prompt: task.negative.trim() || null
        });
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
      toast(`已把 ${payloadJobs.length} 个任务交给设备，关闭网页也会继续。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
      setBusy(null);
    } finally {
      submitting = false;
      // A rejected submission leaves the list ready to try again; a submitted
      // one stays locked by the queue's busy state.
      renderDraft();
    }
  }

  async function runFromForm() {
    if (!readGenerationParams()) return;
    // The form alone, one picture; the task list below is not part of this run.
    start([taskFromForm('单张生成')], { ultrafix: false, restSeconds: 0, clearDraft: false });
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
        toast(`无法读取任务状态：${errorText(error)}。任务可能仍在设备上运行，重新进入本页可再次跟踪。`, 'error', 12000);
      }
    } finally {
      polling = false;
    }
  }

  function announce(queue) {
    if (queue.state === 'completed' && (queue.done || queue.failed)) {
      Notifier.finished(
        '任务已完成',
        `成功 ${queue.done} 个${queue.failed ? `，失败 ${queue.failed} 个` : ''}。结果已保存到历史。`);
    } else if (queue.state === 'completed') {
      toast(`任务未能运行：${queue.message || '未知原因'}`, 'error', 10000);
    } else if (queue.state === 'cancelled') {
      toast(`任务已取消：完成了 ${queue.done} 个。`, 'info');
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
        if (!state.busy) setBusy('queue', '任务运行中');
        startPolling();
      } else if (state.busy === 'queue') {
        setBusy(null);
      }
      if (before && before !== status.state && !status.active) announce(status);
    } catch (error) {
      // The status is optional: the create view works without it until a batch is submitted.
    }
  }

  function statusText(queue, current) {
    if (queue.state === 'preparing') return '正在让设备准备模型…';
    if (queue.state === 'paused') return '已暂停：当前任务完成后不再开始新任务。';
    if (queue.state === 'resting') return `任务间隔：休息 ${queue.rest_remaining} 秒后开始下一个任务。`;
    if (queue.state === 'completed') return queue.message ? `任务未能运行：${queue.message}` : `全部结束：成功 ${queue.done} 个${queue.failed ? `，失败 ${queue.failed} 个` : ''}。`;
    if (queue.state === 'cancelled') return `已取消：完成了 ${queue.done} 个任务。`;
    if (current && current.total_steps > 0) return `正在执行第 ${queue.current + 1} 个任务 · 第 ${current.step} / ${current.total_steps} 步${taskPaceText(current)}`;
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
      side.push(h('button', { class: 'button small icon-only ghost', type: 'button', 'data-allow-busy': '', title: '从任务列表移除', onclick: () => command(`/api/batch/remove?index=${index}`) }, icon('i-x')));
    }
    const progress = job.status === 'running' && job.progress > 0
      ? h('div', { class: 'job-progress' }, h('div', { style: `width:${Math.round(job.progress * 100)}%` }))
      : null;
    const pictures = (job.has_image ? 1 : 0) + (job.references || 0);
    return h('div', { class: `job-row${job.status === 'running' ? ' current' : ''}` },
      thumb,
      h('div', { class: 'job-main' },
        h('div', { class: 'job-title' },
          h('span', { class: 'name', text: `${index + 1}. ${job.label}` }),
          h('span', { class: 'badge', text: KIND_NAMES[job.kind] || job.kind }),
          pictures ? h('span', { class: 'badge', text: `${pictures} 张图` }) : null,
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
    prioritizeLiveStatus(Boolean(queue && queue.active));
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
      // A new task started: follow it instead of a result the user picked earlier.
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
    if (state.busy === 'queue') setActivity(queue.state === 'resting' ? `休息中 ${queue.rest_remaining}s` : `任务 ${queue.done}/${queue.total}`);
  }

  onBusy(() => {
    // Only the run controls carry data-allow-busy; starting another batch waits.
    $('startQueue').disabled = Boolean(state.busy) || submitting || tasks.length === 0;
    $('addTask').disabled = Boolean(state.busy);
    $('addRepeat').disabled = Boolean(state.busy);
    const pictureless = Boolean(state.busy) || !(state.catalog && state.catalog.use_img2img);
    $('batchImagesInput').disabled = pictureless;
    $('batchFromLibrary').disabled = pictureless;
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
    $('batchFromLibrary').disabled = !catalog || !catalog.use_img2img || Boolean(state.busy);
    $('queueComposer').hidden = !catalog || catalog.models.length === 0;
    renderDraft();
  });

  function init() {
    renderDraft();
    $('addTask').addEventListener('click', () => addFromForm(1));
    $('addRepeat').addEventListener('click', () => {
      const count = Math.max(1, Math.round(Number($('repeatCount').value) || 1));
      addFromForm(count);
    });
    $('batchImagesInput').addEventListener('change', (event) => {
      addImages(Array.from(event.target.files));
    });
    $('batchFromLibrary').addEventListener('click', addFromLibrary);
    $('startQueue').addEventListener('click', () => {
      if (!tasks.length) return;
      start(tasks.slice(), {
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
      if (await confirmDialog('取消这批任务？', '正在生成的任务会被中断，之后不再开始新任务。已完成的结果保留在历史中。', '取消任务', true)) {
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
