'use strict';

// The history view: the device's generation history as a grid with filters, a
// viewer for one picture, deletion of several at once, and backups.

const History = (() => {
  const PAGE = 60;
  const MODE_NAMES = {
    TXT2IMG: '文生图', IMG2IMG: '图生图', INPAINT: '局部重绘', EDIT: '参考编辑', ULTRAFIX: 'UltraFix', UNKNOWN: '未知'
  };
  const DENOISE_MODES = ['IMG2IMG', 'INPAINT', 'EDIT', 'ULTRAFIX'];
  let items = [];
  let total = 0;
  let knownModels = [];
  let loading = false;
  let loadedAt = 0;
  let selectionMode = false;
  let moreObserver = null;
  let searchTimer = null;
  const selected = new Set();

  function favoritesOnly() {
    return $('historyFavOnly').getAttribute('aria-pressed') === 'true';
  }

  async function load(reset) {
    if (loading) return;
    loading = true;
    $('historyMore').hidden = false;
    $('historyMore').textContent = items.length ? '正在加载更多…' : '正在读取历史…';
    try {
      const params = new URLSearchParams();
      if ($('historyModel').value) params.set('model', $('historyModel').value);
      if ($('historyMode').value) params.set('mode', $('historyMode').value);
      if (favoritesOnly()) params.set('favorite', '1');
      params.set('sort', $('historySort').value);
      const search = $('historySearch').value.trim();
      if (search) params.set('q', search);
      const offset = reset ? 0 : items.length;
      params.set('offset', String(offset));
      params.set('limit', String(PAGE));
      const data = await fetchJson(`/api/history?${params.toString()}`);
      if (reset) {
        items = [];
        selected.clear();
        $('historyGrid').replaceChildren();
      }
      items = items.concat(data.items);
      total = data.total;
      knownModels = data.models || [];
      renderModelOptions();
      const grid = $('historyGrid');
      data.items.forEach((item, index) => grid.append(tile(item, offset + index)));
      updateChrome();
      loadedAt = Date.now();
    } catch (error) {
      toast(errorText(error), 'error');
      $('historyMore').textContent = '读取失败，点击重试。';
    } finally {
      loading = false;
    }
  }

  // The filter lists the models that have history, plus the ones installed.
  function renderModelOptions() {
    const select = $('historyModel');
    const current = select.value;
    const ids = Array.from(new Set(knownModels.concat((state.catalog ? state.catalog.models : []).map((model) => model.id)))).sort();
    const names = {};
    (state.catalog ? state.catalog.models : []).forEach((model) => { names[model.id] = model.name; });
    select.replaceChildren(h('option', { value: '' }, '全部模型'), ...ids.map((id) => h('option', { value: id, text: names[id] && names[id] !== id ? `${names[id]} (${id})` : id })));
    select.value = ids.includes(current) ? current : '';
  }

  function tile(item, index) {
    const element = h('div', {
      class: `tile${selected.has(item.id) ? ' selected' : ''}`, role: 'button', tabindex: '0',
      title: item.prompt || `历史 #${item.id}`, 'aria-label': `查看第 ${index + 1} 张图片`,
      onclick: () => { if (selectionMode) toggle(item.id, element); else openViewer(item); },
      onkeydown: (event) => {
        if (event.key === 'Enter' || event.key === ' ') {
          event.preventDefault();
          if (selectionMode) toggle(item.id, element); else openViewer(item);
        }
      }
    }, h('img', {
      src: item.thumb_url, alt: item.prompt || '生成结果', loading: 'lazy', decoding: 'async',
      onload: (event) => event.target.classList.add('loaded')
    }), h('div', { class: 'tile-caption', text: `${item.model_name} · ${item.width}×${item.height} · ${formatTime(item.timestamp)}` }));
    const favorite = h('button', {
      class: `tile-fav${item.favorite ? ' on' : ''}`, type: 'button',
      title: item.favorite ? '取消收藏' : '收藏', 'aria-label': item.favorite ? '取消收藏' : '收藏',
      onclick: (event) => {
        event.stopPropagation();
        setFavorite(item, !item.favorite, favorite);
      }
    }, icon('i-star'));
    const check = h('button', {
      class: 'tile-check', type: 'button', 'aria-label': '选择这张图片', tabindex: selectionMode ? 0 : -1,
      onclick: (event) => {
        event.stopPropagation();
        toggle(item.id, element);
      }
    }, icon('i-check'));
    element.dataset.id = String(item.id);
    element.append(favorite, check);
    return element;
  }

  function toggle(id, element) {
    if (selected.has(id)) selected.delete(id);
    else selected.add(id);
    element.classList.toggle('selected', selected.has(id));
    updateChrome();
  }

  function updateChrome() {
    $('historyCount').textContent = total ? `${items.length} / ${total} 张` : (loading ? '' : '没有符合条件的记录');
    $('historyMore').textContent = items.length < total ? '向下滚动加载更多…' : (items.length ? '已经全部加载。' : '');
    $('historyMore').hidden = !(items.length && items.length >= total);
    $('historyGrid').classList.toggle('selecting', selectionMode);
    document.querySelectorAll('.tile-check').forEach((button) => { button.tabIndex = selectionMode ? 0 : -1; });
    $('historySelectToggle').textContent = selectionMode ? '退出多选' : '多选';
    const bar = $('historySelectionBar');
    if (!selectionMode) {
      bar.hidden = true;
      return;
    }
    bar.hidden = false;
    bar.replaceChildren(
      h('strong', { text: `已选择 ${selected.size} 张` }),
      h('div', { class: 'button-row' },
        h('button', { class: 'button small', type: 'button', onclick: () => { items.forEach((item) => selected.add(item.id)); $('historyGrid').querySelectorAll('.tile').forEach((element) => element.classList.add('selected')); updateChrome(); } }, '选中已加载的全部'),
        h('button', { class: 'button small', type: 'button', onclick: () => { selected.clear(); $('historyGrid').querySelectorAll('.tile.selected').forEach((element) => element.classList.remove('selected')); updateChrome(); } }, '清除选择'),
        h('button', { class: 'button small danger', type: 'button', disabled: selected.size === 0, onclick: () => removeSelected() }, icon('i-trash'), '删除所选')));
  }

  async function setFavorite(item, favorite, button) {
    try {
      await fetchJson('/api/history/favorite', jsonOptions({ id: item.id, favorite }));
      item.favorite = favorite;
      button.classList.toggle('on', favorite);
      button.title = favorite ? '取消收藏' : '收藏';
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  async function remove(ids, after) {
    if (!(await confirmDialog('删除图片', `确定删除 ${ids.length} 张图片？此操作无法撤销。`, '删除', true))) return;
    try {
      const result = await fetchJson('/api/history/delete', jsonOptions({ ids }));
      toast(`已删除 ${result.deleted} 张图片。`, 'success');
      if (after) after();
      await load(true);
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  function removeSelected() {
    if (!selected.size) return;
    const ids = Array.from(selected);
    remove(ids, () => {
      selectionMode = false;
    });
  }

  function field(label, value) {
    return [h('dt', { text: label }), h('dd', { text: value === null || value === undefined ? '—' : String(value) })];
  }

  function openViewer(item) {
    const favoriteButton = h('button', { class: 'button', type: 'button', onclick: async () => {
      const next = !item.favorite;
      try {
        await fetchJson('/api/history/favorite', jsonOptions({ id: item.id, favorite: next }));
        item.favorite = next;
        const tileElement = $('historyGrid').querySelector(`.tile[data-id="${item.id}"] .tile-fav`);
        if (tileElement) tileElement.classList.toggle('on', next);
        favoriteButton.replaceChildren(icon('i-star'), next ? '取消收藏' : '收藏');
      } catch (error) {
        toast(errorText(error), 'error');
      }
    } }, icon('i-star'), item.favorite ? '取消收藏' : '收藏');
    const facts = [
      ...field('模型', item.model_name),
      ...field('模式', MODE_NAMES[item.mode] || item.mode),
      ...field('尺寸', `${item.width} × ${item.height}`),
      ...field('种子', item.seed),
      ...field('步数 / CFG', `${item.steps} / ${item.cfg}`),
      ...field('调度器', item.scheduler),
      ...(DENOISE_MODES.includes(item.mode) ? field('去噪强度', item.denoise) : []),
      ...field('耗时', item.generation_time),
      ...field('时间', formatTime(item.timestamp)),
      ...field('文件', formatBytes(item.file_bytes)),
      ...(item.upscaler_id ? field('放大模型', item.upscaler_id) : [])
    ];
    openModal(
      `历史 #${item.id}`,
      h('div', { class: 'viewer' },
        h('div', { class: 'viewer-media' }, h('img', { src: item.image_url, alt: item.prompt || '生成结果' })),
        h('div', { class: 'viewer-side' },
          h('dl', { class: 'kv' }, facts),
          h('div', {}, h('div', { class: 'field-hint', text: '正向提示词' }), h('div', { class: 'prompt-box', text: item.prompt || '（空）' })),
          item.negative_prompt ? h('div', {}, h('div', { class: 'field-hint', text: '负向提示词' }), h('div', { class: 'prompt-box', text: item.negative_prompt })) : null)),
      h('div', { class: 'button-row' },
        h('button', { class: 'button', type: 'button', onclick: () => reuseParams(item) }, '复用参数'),
        h('button', { class: 'button', type: 'button', onclick: () => useAsBaseImage(item) }, icon('i-image'), '用作图生图基础图'),
        h('button', { class: 'button', type: 'button', onclick: () => Upscale.fromHistory(item) }, icon('i-zap'), '图像超分辨率'),
        h('a', { class: 'button', href: `${item.image_url}?download=1`, download: `localdream-${item.id}` }, icon('i-download'), '下载原图'),
        favoriteButton,
        h('button', { class: 'button danger', type: 'button', onclick: async () => {
          // Close first: the confirm dialog replaces this viewer.
          $('modalRoot').replaceChildren();
          await remove([item.id]);
        } }, icon('i-trash'), '删除')),
      '');
  }

  // Puts a stored run's settings back on the create form, so it can be run again.
  async function reuseParams(item) {
    const catalog = state.catalog;
    const model = catalog ? catalog.models.find((entry) => entry.id === item.model_id) : null;
    if (catalog && model) {
      $('modelSelect').value = model.id;
      applyModel(model);
    }
    $('promptInput').value = item.prompt || '';
    $('negativePromptInput').value = item.negative_prompt || '';
    $('stepsInput').value = item.steps;
    $('cfgInput').value = item.cfg;
    ensureScheduler(item.scheduler);
    $('seedInput').value = item.seed === null || item.seed === undefined ? '' : String(item.seed);
    if (DENOISE_MODES.includes(item.mode)) {
      $('denoiseInput').value = item.denoise;
      $('denoiseRange').value = item.denoise;
    }
    $('widthInput').value = item.width;
    $('heightInput').value = item.height;
    $('modelStatus').textContent = model ? `已载入历史 #${item.id} 的参数。` : `已载入历史 #${item.id} 的参数；模型 ${item.model_name} 未安装，请先选择模型。`;
    $('modalRoot').replaceChildren();
    switchView('create');
    toast(`已把历史 #${item.id} 的参数填入创作表单。`, 'success');
  }

  async function useAsBaseImage(item) {
    try {
      const response = await request(item.image_url);
      const extension = response.headers.get('Content-Type') === 'image/jpeg' ? 'jpg' : 'png';
      await setBaseImageFromBlob(await response.blob(), `history-${item.id}.${extension}`);
      $('modalRoot').replaceChildren();
      switchView('create');
      toast('已把这张图片设为图生图的基础图片。', 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  // A plain link would save an error body as a zip, so the counts are checked first.
  async function downloadBackup(favoritesOnly) {
    try {
      const settings = await Settings.get();
      const backup = settings.backup || {};
      const count = favoritesOnly ? backup.favorite_count : backup.total_count;
      if (!count) {
        toast(favoritesOnly ? '没有收藏的记录可导出。' : '还没有可导出的历史记录。', 'error');
        return;
      }
      const stamp = new Date().toISOString().slice(0, 19).replace(/[-:T]/g, '');
      const link = h('a', { href: favoritesOnly ? '/api/history/backup?favorites=1' : '/api/history/backup', download: `LocalDream_history_${stamp}.zip` });
      document.body.append(link);
      link.click();
      link.remove();
      toast(`正在导出 ${count} 张图片，文件较大时需要一些时间。`);
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  async function importBackup(file) {
    try {
      const result = await uploadWithProgress('/api/history/backup/import', file, (fraction) => {
        toast(`正在上传备份：${Math.round(fraction * 100)}%`, 'info', 1200);
      });
      const orphans = result.orphan_models || [];
      openModal('导入完成',
        h('div', { class: 'item-body' },
          h('p', { class: 'modal-text', text: `已导入 ${result.imported} 条，跳过重复 ${result.duplicates} 条，失败 ${result.failed} 条。` }),
          orphans.length ? h('div', { class: 'callout warn' }, icon('i-alert'), h('span', {}, '备份中有 ', h('strong', { text: String(orphans.length) }), ` 个模型未安装：${orphans.join('、')}。这些记录已导入，可在“全部模型”下查看。`)) : null),
        null, 'small');
      await load(true);
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  function reset() {
    selectionMode = false;
    load(true);
  }

  function init() {
    $('historyRefresh').addEventListener('click', () => load(true));
    $('historyModel').addEventListener('change', reset);
    $('historyMode').addEventListener('change', reset);
    $('historySort').addEventListener('change', reset);
    $('historyFavOnly').addEventListener('click', () => {
      $('historyFavOnly').setAttribute('aria-pressed', favoritesOnly() ? 'false' : 'true');
      reset();
    });
    $('historySearch').addEventListener('input', () => {
      window.clearTimeout(searchTimer);
      searchTimer = window.setTimeout(reset, 400);
    });
    $('historySelectToggle').addEventListener('click', () => {
      selectionMode = !selectionMode;
      if (!selectionMode) {
        selected.clear();
        $('historyGrid').querySelectorAll('.tile.selected').forEach((element) => element.classList.remove('selected'));
      }
      updateChrome();
    });
    $('historyBackupAll').addEventListener('click', (event) => { event.preventDefault(); downloadBackup(false); });
    $('historyBackupFav').addEventListener('click', (event) => { event.preventDefault(); downloadBackup(true); });
    $('historyImportBackup').addEventListener('click', () => $('historyImportInput').click());
    $('historyImportInput').addEventListener('change', (event) => {
      const file = event.target.files && event.target.files[0];
      event.target.value = '';
      if (file) importBackup(file);
    });
    $('historyMore').addEventListener('click', () => {
      if (!loading) load(items.length < total ? false : true);
    });
    if ('IntersectionObserver' in window) {
      moreObserver = new IntersectionObserver((entries) => {
        if (entries.some((entry) => entry.isIntersecting) && items.length < total) load(false);
      }, { rootMargin: '600px' });
      moreObserver.observe($('historyMore'));
    }
    onViewEnter('history', () => {
      if (!items.length || Date.now() - loadedAt > 15000) load(true);
      else renderModelOptions();
    });
  }

  return { init, reload: () => load(true) };
})();
