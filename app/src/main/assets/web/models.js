'use strict';

// The models view: built-in and custom models, upscalers, imports from the
// browser, embeddings and the files inside each model folder.

/** Asks for one line of text; resolves null when cancelled. */
function promptDialog(title, label, value) {
  return new Promise((resolve) => {
    const input = h('input', { class: 'input', type: 'text', value: value || '', 'aria-label': label });
    const submit = () => {
      const text = input.value.trim();
      if (!text) {
        input.focus();
        return;
      }
      resolve(text);
      dismiss();
    };
    const dismiss = openModal(
      title,
      h('label', { class: 'label' }, label, h('div', { style: 'height:8px' }), input),
      h('div', { class: 'button-row' },
        h('button', { class: 'button', type: 'button', onclick: () => { dismiss(); resolve(null); } }, '取消'),
        h('button', { class: 'button primary', type: 'button', onclick: submit }, '确定')),
      'small',
      () => resolve(null)
    );
    input.addEventListener('keydown', (event) => {
      if (event.key === 'Enter') {
        event.preventDefault();
        submit();
      }
    });
  });
}

/** Uploads a file with progress, which fetch cannot report without a duplex stream. */
function uploadWithProgress(url, blob, onProgress) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('POST', url);
    xhr.setRequestHeader('Content-Type', blob.type || 'application/octet-stream');
    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable && onProgress) onProgress(event.loaded / event.total);
    };
    xhr.onerror = () => reject(new Error('上传中断，请重试'));
    xhr.onload = () => {
      let body = null;
      try {
        body = JSON.parse(xhr.responseText);
      } catch (_) { /* The status code is enough to report a failure. */ }
      if (xhr.status >= 200 && xhr.status < 300) resolve(body);
      else reject(new Error((body && body.error) || `上传失败（HTTP ${xhr.status}）`));
    };
    xhr.send(blob);
  });
}

function badge(text, kind) {
  return h('span', { class: `badge ${kind || ''}`, text });
}

const Models = (() => {
  let data = null;
  let loadedAt = 0;
  let loading = false;
  let timer = null;
  let filter = 'all';
  let lastErrorAt = 0;

  function activeWork() {
    const download = data && data.download ? data.download.state : 'idle';
    const phase = data && data.import ? data.import.phase : 'none';
    const moving = Boolean(data && data.storage && data.storage.move && data.storage.move.state === 'moving');
    return download === 'downloading' || download === 'extracting' || phase === 'uploading' ||
      phase === 'converting' || moving;
  }

  function schedule() {
    if (timer) window.clearInterval(timer);
    timer = null;
    if (activeWork()) timer = window.setInterval(load, 1500);
  }

  async function load() {
    if (loading) return;
    loading = true;
    try {
      data = await fetchJson('/api/models');
      loadedAt = Date.now();
      render();
    } catch (error) {
      if (!data) {
        $('modelsContent').replaceChildren(h('div', { class: 'callout error' }, icon('i-alert'), h('span', { text: `${errorText(error)}。点击右上角“刷新”重试。` })));
      } else if (Date.now() - lastErrorAt > 10000) {
        // Polling while a download runs would otherwise repeat this every second.
        lastErrorAt = Date.now();
        toast(errorText(error), 'error');
      }
    } finally {
      loading = false;
      schedule();
    }
  }

  async function act(path, payload) {
    try {
      await fetchJson(path, jsonOptions(payload || {}));
      await load();
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  function modelItem(model) {
    const actions = [];
    const downloading = data.download && data.download.model_id === model.id &&
      (data.download.state === 'downloading' || data.download.state === 'extracting');
    if (model.downloaded) {
      actions.push(h('button', {
        class: 'button small ghost', type: 'button', title: model.pinned ? '取消置顶' : '置顶',
        style: model.pinned ? 'color:var(--accent-strong)' : '', onclick: () => act('/api/models/pin', { id: model.id, pinned: !model.pinned })
      }, icon('i-pin'), model.pinned ? '已置顶' : '置顶'));
      if (model.is_custom) {
        actions.push(h('button', {
          class: 'button small', type: 'button', onclick: async () => {
            const name = await promptDialog('重命名模型', '新的模型名称（也是历史记录关联的名称）', model.id);
            if (name !== null) await act('/api/models/rename', { id: model.id, name });
          }
        }, icon('i-edit'), '重命名'));
      }
      actions.push(h('button', { class: 'button small danger', type: 'button', onclick: async () => {
        const choice = await removeModel(model);
        if (choice) await act('/api/models/delete', { id: model.id, keep_history: choice.keepHistory });
      } }, icon('i-trash'), '删除'));
    } else if (model.downloadable) {
      actions.push(h('button', { class: 'button small primary', type: 'button', onclick: () => act('/api/models/download', { id: model.id }) }, icon('i-download'), '下载'));
    }
    const tags = [badge(model.run_on_cpu ? 'CPU' : 'NPU', 'accent')];
    if (model.is_sdxl) tags.push(badge('SDXL'));
    if (model.is_anima) tags.push(badge('Anima'));
    if (model.dit_kind) tags.push(badge(`DiT · ${model.dit_kind}`));
    if (model.is_custom) tags.push(badge('自定义'));
    if (model.downloaded) tags.push(badge('已安装', 'ok'));
    const meta = [model.size_label && model.size_label !== 'Custom' ? `约 ${model.size_label}` : null];
    if (model.downloaded) meta.push(`占用 ${formatBytes(model.size_bytes)}`, `${model.file_count} 个文件`);
    const row = h('div', { class: 'item' },
      h('div', { class: 'item-body' },
        h('div', { class: 'item-title' }, h('span', { class: 'name', text: model.name }), tags),
        model.description ? h('div', { class: 'item-desc', text: model.description }) : null,
        h('div', { class: 'item-meta', text: meta.filter(Boolean).join(' · ') })),
      h('div', { class: 'item-actions' }, downloading ? cancelDownloadButton() : actions));
    if (downloading && data.download.state === 'downloading' && data.download.total_bytes > 0) {
      row.append(h('div', { class: 'item-progress' },
        h('div', { class: 'item-meta', text: `${(data.download.progress * 100).toFixed(0)}% · ${formatBytes(data.download.downloaded_bytes)} / ${formatBytes(data.download.total_bytes)}` }),
        h('div', { class: 'progress-track' }, h('div', { class: 'progress-bar', style: `width:${Math.round(data.download.progress * 100)}%` }))));
    } else if (downloading) {
      row.append(h('div', { class: 'item-progress' }, h('div', { class: 'item-meta', text: '正在解压…' })));
    }
    return row;
  }

  function cancelDownloadButton() {
    return h('button', { class: 'button small danger', type: 'button', onclick: () => act('/api/models/cancel_download') }, icon('i-x'), '取消下载');
  }

  function removeModel(model) {
    return new Promise((resolve) => {
      const keep = h('input', { type: 'checkbox', checked: true });
      let decided = false;
      const finish = (value) => {
        decided = true;
        resolve(value);
        dismiss();
      };
      const dismiss = openModal(
        '删除模型',
        h('div', { class: 'item-body' },
          h('p', { class: 'modal-text', text: `确定从设备上删除“${model.name}”（${formatBytes(model.size_bytes)}）？此操作无法撤销。` }),
          h('label', { class: 'check-field' }, keep, h('span', {}, '保留生成历史', h('span', { class: 'field-hint', text: '删除模型后，它的图片仍可在历史页查看' })))),
        h('div', { class: 'button-row' },
          h('button', { class: 'button', type: 'button', onclick: () => finish(null) }, '取消'),
          h('button', { class: 'button danger', type: 'button', onclick: () => finish({ keepHistory: keep.checked }) }, '删除')),
        'small',
        () => { if (!decided) resolve(null); }
      );
    });
  }

  function storageBar() {
    const storage = data.storage || {};
    const place = storage.location === 'downloads' ? 'Download/LocalDream' : '应用存储';
    return h('div', { class: 'storage-bar' },
      h('div', { class: 'storage-bar-top' },
        h('span', {}, '模型占用 ', h('strong', { text: formatBytes(storage.model_bytes) }), ` · 存储位置：${place}`),
        h('span', { text: `该位置可用 ${formatBytes(storage.root_usable_bytes)}` })),
      storage.access_lost ? h('div', { class: 'callout error' }, icon('i-alert'), h('span', { text: '“所有文件访问权限”已被关闭，无法读取 Download 文件夹中的模型。请在手机上重新授权。' })) : null);
  }

  function importBox(kind) {
    const isZip = kind === 'npu_zip';
    const name = h('input', { class: 'input', type: 'text', placeholder: '例如 my_model', 'aria-label': '模型名称' });
    const clip = h('select', { class: 'select', 'aria-label': 'Clip Skip' }, h('option', { value: '1' }, 'Clip Skip 1'), h('option', { value: '2' }, 'Clip Skip 2'));
    const fileInput = h('input', { class: 'file-input', type: 'file', accept: isZip ? 'application/zip,.zip' : '.safetensors' });
    const loraInput = isZip ? null : h('input', { class: 'file-input', type: 'file', accept: '.safetensors', multiple: true });
    const fileLabel = h('label', { class: 'file-label' },
      icon('i-upload'),
      h('span', { class: 'file-copy' },
        h('span', { class: 'file-title', text: isZip ? '选择模型 ZIP 压缩包' : '选择 model.safetensors' }),
        h('span', { class: 'file-subtitle', text: '上传时直接写入设备，不经过浏览器内存' })));
    const loraLabel = loraInput ? h('label', { class: 'file-label' },
      icon('i-plus'),
      h('span', { class: 'file-copy' },
        h('span', { class: 'file-title', text: '添加 LoRA 文件（可选，可多选）' }),
        h('span', { class: 'file-subtitle', text: '合并进模型，转换后删除' }))) : null;
    const start = h('button', { class: 'button primary', type: 'button' }, icon('i-upload'), isZip ? '导入 ZIP' : '上传并转换');
    const progress = h('div', { class: 'item-progress', hidden: true });
    let files = [];
    fileInput.addEventListener('change', () => {
      files = Array.from(fileInput.files);
      const title = fileLabel.querySelector('.file-title');
      title.textContent = files.length ? files.map((file) => file.name).join('、') : (isZip ? '选择模型 ZIP 压缩包' : '选择 model.safetensors');
      fileInput.value = '';
    });
    const loras = [];
    if (loraInput) {
      loraInput.addEventListener('change', () => {
        loras.push(...Array.from(loraInput.files));
        loraInput.value = '';
        loraLabel.querySelector('.file-title').textContent = loras.length ? `已添加 ${loras.length} 个 LoRA：${loras.map((file) => file.name).join('、')}` : '添加 LoRA 文件（可选，可多选）';
      });
    }
    const showProgress = (text, fraction) => {
      progress.hidden = false;
      progress.replaceChildren(
        h('div', { class: 'item-meta', text }),
        h('div', { class: `progress-track${fraction === null ? ' indeterminate' : ''}` },
          h('div', { class: 'progress-bar', style: `width:${fraction === null ? 0 : Math.round(fraction * 100)}%` })));
    };
    start.addEventListener('click', async () => {
      if (!files.length) {
        toast(isZip ? '请先选择模型 ZIP 压缩包。' : '请先选择 model.safetensors 文件。', 'error');
        return;
      }
      start.disabled = true;
      try {
        const begun = await fetchJson('/api/models/import/begin', {
          method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ name: name.value.trim(), kind, clip_skip: Number(clip.value) })
        });
        const token = begun.token;
        try {
          await uploadWithProgress(`/api/models/import/upload?token=${encodeURIComponent(token)}&role=model`, files[0],
            (fraction) => showProgress('正在上传…', fraction));
          if (loras.length) {
            for (const [index, lora] of loras.entries()) {
              await uploadWithProgress(`/api/models/import/upload?token=${encodeURIComponent(token)}&role=lora&index=${index + 1}`, lora,
                (fraction) => showProgress(`正在上传 LoRA ${index + 1}/${loras.length}…`, fraction));
            }
          }
          await fetchJson('/api/models/import/complete', jsonOptions({ token, lora_weights: loras.map(() => 1.0) }));
          showProgress('上传完成，设备正在处理…', null);
        } catch (error) {
          fetch('/api/models/import/abort', jsonOptions({ token })).catch(() => {});
          throw error;
        }
        toast('文件已上传，设备正在完成导入。', 'success');
        name.value = '';
        files = [];
        loras.length = 0;
        fileLabel.querySelector('.file-title').textContent = isZip ? '选择模型 ZIP 压缩包' : '选择 model.safetensors';
        if (loraLabel) loraLabel.querySelector('.file-title').textContent = '添加 LoRA 文件（可选，可多选）';
        await load();
      } catch (error) {
        toast(errorText(error), 'error');
      } finally {
        start.disabled = false;
      }
    });
    return h('div', { class: 'import-box' },
      h('h3', { text: isZip ? '导入模型 ZIP（NPU 量化包）' : '导入 SD1.5 safetensors' }),
      h('p', { class: 'item-desc', text: isZip
        ? '与应用内“导入模型 ZIP”相同：解压为自定义 NPU 模型。包内文件会平铺到以名称命名的目录。'
        : '与应用内“添加自定义模型”相同：上传后在设备上转换为 CPU 模型，仅支持 SD1.5 架构。' }),
      h('div', { class: 'field' }, h('label', { class: 'label', text: '模型名称' }), name),
      isZip ? null : clip,
      h('div', { class: 'file-box' }, fileInput, fileLabel),
      loraInput ? h('div', { class: 'file-box' }, loraInput, loraLabel) : null,
      progress,
      h('div', { class: 'button-row' }, start));
  }

  function importCard() {
    const info = data.import || { phase: 'none' };
    const running = info.phase === 'uploading' || info.phase === 'converting';
    const lines = [];
    if (running) {
      lines.push(h('div', { class: 'callout' }, h('span', { class: 'spinner' }),
        h('span', {}, h('strong', { text: `${info.model_id} · ${info.phase === 'converting' ? '正在转换' : '正在上传'} ` }),
          formatBytes(info.received_bytes), info.detail ? ` · ${info.detail}` : '')));
    } else if (info.phase === 'done') {
      lines.push(h('div', { class: 'callout success' }, icon('i-check'), h('span', { text: `“${info.model_id}”已导入，可以在“创作”页选择。` })));
    } else if (info.phase === 'failed') {
      lines.push(h('div', { class: 'callout error' }, icon('i-alert'), h('span', { text: `导入“${info.model_id}”失败：${info.detail || '未知原因'}` })));
    }
    return h('section', { class: 'card' },
      h('div', { class: 'card-head' }, h('div', { class: 'card-title-wrap' }, h('div', {}, h('h2', { text: '导入自定义模型' }), h('p', { class: 'card-description', text: '文件直接上传到设备；一个设备同一时间只能进行一个导入任务。' })))),
      h('div', { class: 'card-body' },
        data.device && !data.device.qualcomm ? h('div', { class: 'callout warn' }, icon('i-alert'), h('span', { text: '此设备不是高通平台：导入的 NPU 模型无法在它上面运行。' })) : null,
        ...lines,
        h('div', { class: 'import-grid' }, importBox('npu_zip'), importBox('sd15'))));
  }

  function listCard(title, description, body, extra) {
    return h('section', { class: 'card' },
      h('div', { class: 'card-head' },
        h('div', { class: 'card-title-wrap' }, h('div', {}, h('h2', { text: title }), h('p', { class: 'card-description', text: description }))),
        extra),
      h('div', { class: 'card-body' }, body));
  }

  function upscalerItem(upscaler) {
    return h('div', { class: 'item' },
      h('div', { class: 'item-body' },
        h('div', { class: 'item-title' }, h('span', { class: 'name', text: upscaler.name }), upscaler.downloaded ? badge('已安装', 'ok') : badge('未下载')),
        h('div', { class: 'item-desc', text: upscaler.description }),
        h('div', { class: 'item-meta', text: upscaler.downloaded ? `占用 ${formatBytes(upscaler.size_bytes)}` : '' })),
      h('div', { class: 'item-actions' },
        upscaler.downloaded
          ? h('button', { class: 'button small danger', type: 'button', onclick: async () => {
            if (await confirmDialog('删除放大模型', `确定删除“${upscaler.name}”？之后可以重新下载。`, '删除', true)) {
              await act('/api/models/delete', { id: upscaler.id, keep_history: true });
            }
          } }, icon('i-trash'), '删除')
          : h('button', { class: 'button small primary', type: 'button', onclick: () => act('/api/models/download', { id: upscaler.id }) }, icon('i-download'), '下载')));
  }

  function modelListCard() {
    const segmented = h('div', { class: 'segmented', role: 'group', 'aria-label': '筛选模型' },
      [['all', '全部'], ['installed', '已安装'], ['custom', '自定义']].map(([value, label]) =>
        h('button', { type: 'button', 'aria-pressed': filter === value ? 'true' : 'false', onclick: () => { filter = value; render(); } }, label)));
    let models = data.models.slice();
    if (filter === 'installed') models = models.filter((model) => model.downloaded);
    if (filter === 'custom') models = models.filter((model) => model.is_custom);
    models.sort((a, b) => Number(Boolean(b.pinned)) - Number(Boolean(a.pinned)));
    return listCard('生成模型', `${data.models.filter((model) => model.downloaded).length} / ${data.models.length} 已安装 · 置顶的模型排在前面`,
      models.length ? h('div', { class: 'item-list' }, models.map(modelItem)) : h('div', { class: 'empty-state', text: '没有符合条件的模型。' }), segmented);
  }

  function embeddingCard() {
    const input = h('input', { class: 'file-input', type: 'file', accept: '.safetensors', dataset: { embedding: '1' } });
    const picker = h('div', { class: 'file-box' }, input,
      h('label', { class: 'file-label' }, icon('i-upload'),
        h('span', { class: 'file-copy' },
          h('span', { class: 'file-title', text: '导入 Embedding（.safetensors）' }),
          h('span', { class: 'file-subtitle', text: '同名文件会被替换' }))));
    const rows = data.embeddings.map((embedding) => {
      const remove = h('button', { class: 'button small danger', type: 'button', onclick: async () => {
        if (await confirmDialog('删除 Embedding', `确定删除“${embedding.name}”？`, '删除', true)) {
          await act('/api/embeddings/delete', { name: embedding.name });
        }
      } }, icon('i-trash'), '删除');
      return h('div', { class: 'item' },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title' }, h('span', { class: 'name', text: embedding.name })),
          h('div', { class: 'item-meta', text: formatBytes(embedding.bytes) })),
        h('div', { class: 'item-actions' }, remove));
    });
    const body = h('div', { class: 'item-body' },
      rows.length ? h('div', { class: 'item-list' }, rows) : h('div', { class: 'empty-state', text: '没有 Embedding 文件。' }),
      picker);
    return listCard('Embedding 管理', '文本反演嵌入，保存在设备的 embeddings 目录', body);
  }

  function fileRow(folder, file) {
    const remove = h('button', { class: 'button small icon-only ghost', type: 'button', title: `删除 ${file.name}`, onclick: async () => {
      if (await confirmDialog('删除文件', `确定删除“${folder.name}/${file.name}”？`, '删除', true)) {
        await act('/api/files/delete', { folder: folder.name, name: file.name });
      }
    } }, icon('i-trash'));
    return h('tr', {},
      h('td', { text: file.name }),
      h('td', { class: 'num', text: formatBytes(file.bytes) }),
      h('td', {}, remove));
  }

  function folderDetails(folder) {
    const table = h('table', { class: 'file-table' },
      h('thead', {}, h('tr', {}, h('th', { text: '文件' }), h('th', { class: 'num', text: '大小' }), h('th', { text: '' }))),
      h('tbody', {}, folder.files.map((file) => fileRow(folder, file))));
    const parts = [h('div', { class: 'file-table-scroll' }, table)];
    if (folder.cache_bytes > 0) {
      parts.push(h('div', { class: 'button-row' }, h('button', { class: 'button small', type: 'button', onclick: async () => {
        if (await confirmDialog('清除缓存', '清除该模型的提示词缓存和 OpenCL 缓存？下次使用时会重新生成。', '清除缓存', true)) {
          await act('/api/files/clear_cache', { folder: folder.name });
        }
      } }, icon('i-trash'), `清除缓存（${formatBytes(folder.cache_bytes)}）`)));
    }
    return h('details', { class: 'details' },
      h('summary', {}, icon('i-folder'), folder.name,
        h('span', { class: 'badge', text: `${folder.files.length} 个文件` }),
        folder.cache_bytes > 0 ? h('span', { class: 'badge warn', text: `缓存 ${formatBytes(folder.cache_bytes)}` }) : null),
      h('div', { class: 'details-body' }, parts));
  }

  function filesCard() {
    const body = data.folders && data.folders.length
      ? h('div', { class: 'item-list' }, data.folders.map(folderDetails))
      : h('div', { class: 'empty-state', text: '模型目录是空的。' });
    return listCard('文件管理', '每个模型目录中的文件。删除模型文件可能使该模型无法使用。', body);
  }

  function render() {
    if (!data) return;
    $('modelsContent').replaceChildren(
      storageBar(),
      importCard(),
      listCard('放大模型', '用于“图像超分辨率”和生成后放大', data.upscalers.length ? h('div', { class: 'item-list' }, data.upscalers.map(upscalerItem)) : h('div', { class: 'empty-state', text: '此设备没有可用的放大模型。' })),
      modelListCard(),
      embeddingCard(),
      filesCard());
  }

  // Embedding import shares the file input created in embeddingCard().
  async function importEmbedding(file) {
    try {
      await uploadWithProgress(`/api/embeddings/import?name=${encodeURIComponent(file.name)}`, file);
      toast(`Embedding“${file.name}”已导入。`, 'success');
      await load();
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  $('modelsContent').addEventListener('change', (event) => {
    if (!event.target.dataset.embedding) return;
    const file = event.target.files && event.target.files[0];
    event.target.value = '';
    if (file) importEmbedding(file);
  });

  onViewEnter('models', () => {
    if (!data || Date.now() - loadedAt > 10000) load();
  });
  $('modelsRefresh').addEventListener('click', load);

  return { load, refresh: load };
})();
