'use strict';

// The input library: pictures sent from this computer that stay on the phone.
// Every picture uploaded for a task is kept here (until switched off), and
// pictures dropped on this page are stored without generating anything.
// Pictures are filed in folders, which are names on the phone, not directories.

const Inputs = (() => {
  const MAX_IMAGE_BYTES = 32 * 1024 * 1024;
  const MAX_FOLDER_LENGTH = 60;
  // "all" shows every picture; the empty string is the pictures outside any folder.
  const ALL = 'all';
  const UNFILED = '';
  let items = [];
  let folders = [];
  let unfiledCount = 0;
  let allCount = 0;
  let allBytes = 0;
  let limitBytes = 0;
  let currentFolder = ALL;
  let selectionMode = false;
  let loadedAt = 0;
  // Only the latest read may update the page; see load().
  let loadSequence = 0;
  let sending = false;
  const selected = new Set();

  function isPicture(file) {
    return /^image\/(png|jpeg)$/i.test(file.type || '') || (file.type === '' && /\.(png|jpe?g)$/i.test(file.name || ''));
  }

  function folderQuery(folder) {
    return folder === ALL ? '' : `?folder=${encodeURIComponent(folder)}`;
  }

  function folderName(folder) {
    return folder === ALL ? '全部' : (folder === UNFILED ? '未分类' : folder);
  }

  function inRealFolder() {
    return currentFolder !== ALL && currentFolder !== UNFILED;
  }

  // A picture dropped while "all" is shown is filed nowhere, like any other upload.
  function destination() {
    return inRealFolder() ? currentFolder : folderName(UNFILED);
  }

  async function load() {
    const sequence = ++loadSequence;
    if (!items.length) {
      $('inputsEmpty').hidden = false;
      $('inputsEmpty').replaceChildren(h('span', { class: 'spinner', style: 'display:inline-block;vertical-align:middle;margin-right:8px' }), '正在读取参考图库…');
    }
    try {
      const data = await fetchJson(`/api/inputs${folderQuery(currentFolder)}`);
      // A slower answer for a folder that is no longer open must not replace the open one.
      if (sequence !== loadSequence) return;
      apply(data);
      loadedAt = Date.now();
    } catch (error) {
      if (sequence !== loadSequence) return;
      if (!items.length) $('inputsEmpty').replaceChildren(h('span', { text: `${errorText(error)}。点击“刷新”重试。` }));
      toast(errorText(error), 'error');
    }
  }

  function apply(data) {
    items = Array.isArray(data.items) ? data.items : [];
    folders = Array.isArray(data.folders) ? data.folders : [];
    unfiledCount = Number(data.unfiled_count) || 0;
    allCount = Number(data.all_count) || items.length;
    allBytes = Number(data.all_bytes) || 0;
    limitBytes = Number(data.limit_bytes) || 0;
    $('inputsKeep').checked = Boolean(data.keep_uploads);
    const alive = new Set(items.map((item) => item.id));
    Array.from(selected).forEach((id) => { if (!alive.has(id)) selected.delete(id); });
    if (inRealFolder() && !folders.some((folder) => folder.name === currentFolder)) currentFolder = ALL;
    render();
  }

  function render() {
    $('inputsGrid').replaceChildren(...items.map((item) => makeTile(item, {
      isSelected: selected.has(item.id),
      onActivate: (element) => {
        if (selectionMode) toggle(item.id, element);
        else openViewer(item);
      }
    })));
    $('inputsGrid').classList.toggle('selecting', selectionMode);
    document.querySelectorAll('#inputsGrid .tile-check').forEach((button) => { button.tabIndex = selectionMode ? 0 : -1; });
    $('inputsSelectToggle').textContent = selectionMode ? '退出多选' : '多选';
    $('inputsSelectToggle').disabled = items.length === 0;

    const select = $('inputsFolder');
    select.replaceChildren(
      h('option', { value: ALL, text: `全部（${allCount}）` }),
      h('option', { value: UNFILED, text: `未分类（${unfiledCount}）` }),
      ...folders.map((folder) => h('option', { value: folder.name, text: `${folder.name}（${folder.count}）` })));
    select.value = currentFolder;
    const real = inRealFolder();
    $('inputsFolderRename').hidden = !real;
    $('inputsFolderDelete').hidden = !real;
    $('inputsDropHint').textContent = `原图会保存到手机上的“${destination()}”，不会用来生成。仅支持 PNG / JPEG，单张不超过 32 MiB。`;

    const used = items.reduce((sum, item) => sum + Number(item.bytes || 0), 0);
    $('inputsStats').textContent = items.length
      ? `${folderName(currentFolder)} ${items.length} 张 · 占用 ${formatBytes(used)} / ${formatBytes(limitBytes)}${allBytes >= limitBytes ? '（已满）' : ''}`
      : '';
    $('inputsEmpty').hidden = items.length > 0;
    if (!items.length) {
      $('inputsEmpty').textContent = sending
        ? '正在保存到手机…'
        : (inRealFolder()
          ? `文件夹“${currentFolder}”里还没有图片。把图片拖到上面，或把多选的图片移动到这里。`
          : '参考图库是空的。创作页上传给任务的基础图、遮罩和参考图会自动出现在这里；也可以把图片拖到上面直接存到手机。手机应用的“参考图库”里可以把它们保存到相册。');
    }
    renderSelectionBar();
  }

  function toggle(id, element) {
    if (selected.has(id)) selected.delete(id);
    else selected.add(id);
    if (element) element.classList.toggle('selected', selected.has(id));
    renderSelectionBar();
  }

  function renderSelectionBar() {
    const bar = $('inputsSelectionBar');
    if (!selectionMode) {
      bar.hidden = true;
      return;
    }
    bar.hidden = false;
    const none = selected.size === 0;
    // A Set keeps click order, so the pictures are added in the order chosen.
    const chosen = Array.from(selected).map((id) => items.find((item) => item.id === id)).filter(Boolean);
    bar.replaceChildren(
      h('strong', { text: `已选择 ${selected.size} 张` }),
      h('div', { class: 'button-row' },
        h('button', { class: 'button small', type: 'button', onclick: () => {
          items.forEach((item) => selected.add(item.id));
          $('inputsGrid').querySelectorAll('.tile').forEach((element) => element.classList.add('selected'));
          renderSelectionBar();
        } }, '选中全部'),
        h('button', { class: 'button small', type: 'button', onclick: clearSelection }, '清除选择'),
        h('button', { class: 'button small', type: 'button', disabled: none, onclick: () => addAsReferences(chosen) }, icon('i-image'), '加为参考图'),
        h('button', { class: 'button small', type: 'button', disabled: none, onclick: () => moveDialog(chosen) }, icon('i-folder'), '移动到文件夹'),
        h('button', { class: 'button small danger', type: 'button', disabled: none, onclick: () => remove(chosen) }, icon('i-trash'), '删除所选')));
  }

  function clearSelection() {
    selected.clear();
    $('inputsGrid').querySelectorAll('.tile.selected').forEach((element) => element.classList.remove('selected'));
    renderSelectionBar();
  }

  /** One picture of the grid; [options.onActivate] runs when it is clicked. */
  function makeTile(item, options) {
    const element = h('div', {
      class: `tile${options.isSelected ? ' selected' : ''}`, role: 'button', tabindex: '0',
      title: item.name, 'aria-label': `查看 ${item.name}`,
      onclick: () => options.onActivate(element),
      onkeydown: (event) => {
        if (event.key === 'Enter' || event.key === ' ') {
          event.preventDefault();
          options.onActivate(element);
        }
      }
    }, h('img', {
      src: item.thumb_url, alt: item.name, loading: 'lazy', decoding: 'async',
      onload: (event) => event.target.classList.add('loaded')
    }), h('div', {
      class: 'tile-caption',
      text: `${item.name}${item.width && item.height ? ` · ${item.width}×${item.height}` : ''} · ${formatBytes(item.bytes)}`
    }));
    element.dataset.id = String(item.id);
    element.append(h('button', {
      class: 'tile-check', type: 'button', 'aria-label': '选择这张图片', tabindex: options.checkable ? 0 : -1,
      onclick: (event) => {
        event.stopPropagation();
        options.onActivate(element);
      }
    }, icon('i-check')));
    return element;
  }

  async function fetchBlob(item) {
    const response = await request(item.image_url);
    return response.blob();
  }

  /** Puts a kept picture on the create form as the base image. */
  async function useAsBase(item) {
    try {
      await setBaseImageFromBlob(await fetchBlob(item), item.name);
      $('modalRoot').replaceChildren();
      switchView('create');
      toast(`已把“${item.name}”设为图生图的基础图片。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  /** Adds kept pictures to the create form as reference images. */
  async function addAsReferences(chosen) {
    try {
      for (const item of chosen) {
        const selection = await imageSelection(await fetchBlob(item), item.name);
        state.referenceImages.push({ ...selection, key: `library-${item.id}-${Math.random().toString(16).slice(2)}` });
      }
      renderReferences();
      $('modalRoot').replaceChildren();
      selectionMode = false;
      clearSelection();
      render();
      switchView('create');
      toast(`已把 ${chosen.length} 张图片加为参考图。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  async function remove(chosen) {
    const ids = chosen.map((item) => item.id);
    if (!(await confirmDialog('删除图片', `确定从手机上删除这 ${ids.length} 张图片？用它们生成的结果不受影响。`, '删除', true))) return;
    try {
      const result = await fetchJson('/api/inputs/delete', jsonOptions({ ids }));
      items = items.filter((item) => !ids.includes(item.id));
      ids.forEach((id) => selected.delete(id));
      if (!items.length && selectionMode) {
        selectionMode = false;
        clearSelection();
      }
      render();
      toast(`已删除 ${result.deleted} 张图片。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  function openViewer(item) {
    openModal(
      item.name,
      h('div', { class: 'viewer' },
        h('div', { class: 'viewer-media' }, h('img', { src: item.image_url, alt: item.name })),
        h('div', { class: 'viewer-side' },
          h('dl', { class: 'kv' },
            h('dt', { text: '文件夹' }), h('dd', { text: folderName(item.folder || UNFILED) }),
            h('dt', { text: '尺寸' }), h('dd', { text: item.width && item.height ? `${item.width} × ${item.height}` : '—' }),
            h('dt', { text: '大小' }), h('dd', { text: `${formatBytes(item.bytes)} · ${item.mime === 'image/png' ? 'PNG' : 'JPEG'}` }),
            h('dt', { text: '保存时间' }), h('dd', { text: formatTime(item.created_at) })),
          h('div', { class: 'field-hint', text: '保存在手机上。用作基础图或参考图时不会重新上传。' }))),
      h('div', { class: 'button-row' },
        h('button', { class: 'button primary', type: 'button', onclick: () => useAsBase(item) }, icon('i-image'), '用作基础图'),
        h('button', { class: 'button', type: 'button', onclick: () => addAsReferences([item]) }, icon('i-plus'), '加为参考图'),
        h('a', { class: 'button', href: `${item.image_url}&download=1`, download: item.name }, icon('i-download'), '下载到电脑'),
        h('button', { class: 'button danger', type: 'button', onclick: async () => {
          // Close first: the confirm dialog replaces this viewer.
          $('modalRoot').replaceChildren();
          await remove([item]);
        } }, icon('i-trash'), '从手机删除')),
      '');
  }

  // ---- Folders -----------------------------------------------------------------------------

  async function createFolder() {
    const name = await promptDialog('新建文件夹', '文件夹名称', '');
    if (name === null) return;
    try {
      apply(await fetchJson('/api/inputs/folder/create', jsonOptions({ name })));
      currentFolder = name;
      await load();
      toast(`已新建文件夹“${name}”。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  async function renameFolder() {
    const from = currentFolder;
    const to = await promptDialog(`重命名“${from}”`, '新的文件夹名称', from);
    if (to === null || to === from) return;
    try {
      await fetchJson('/api/inputs/folder/rename', jsonOptions({ name: from, to }));
      currentFolder = to;
      await load();
      toast(`已把“${from}”重命名为“${to}”。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  async function deleteFolder() {
    const name = currentFolder;
    const held = (folders.find((folder) => folder.name === name) || {}).count || 0;
    const text = held
      ? `确定删除文件夹“${name}”？里面的 ${held} 张图片不会被删除，会改为“未分类”。`
      : `确定删除空文件夹“${name}”？`;
    if (!(await confirmDialog('删除文件夹', text, '删除文件夹', true))) return;
    try {
      await fetchJson('/api/inputs/folder/delete', jsonOptions({ name }));
      currentFolder = ALL;
      await load();
      toast(`已删除文件夹“${name}”。`, 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  /** Files the chosen pictures under a folder that is picked or typed in. */
  function moveDialog(chosen) {
    return new Promise((resolve) => {
      const select = h('select', { class: 'select', 'aria-label': '目标文件夹' },
        ...(folders.length ? folders.map((folder) => h('option', { value: folder.name, text: folder.name })) : [h('option', { value: '', text: '还没有文件夹' })]));
      const fresh = h('input', {
        class: 'input', type: 'text', maxlength: String(MAX_FOLDER_LENGTH), 'aria-label': '新文件夹名称',
        placeholder: '填写则新建文件夹并移入', oninput: () => { if (fresh.value.trim()) select.disabled = true; else select.disabled = false; }
      });
      const status = h('p', { class: 'inline-status', role: 'status' });
      const dismiss = openModal(
        `移动 ${chosen.length} 张图片`,
        h('div', { class: 'item-body' },
          h('div', { class: 'field' }, h('div', { class: 'field-head' }, h('label', { class: 'label', text: '移动到已有文件夹' })), select),
          h('div', { class: 'field' }, h('div', { class: 'field-head' }, h('label', { class: 'label', text: '或新建一个' })), fresh),
          status),
        h('div', { class: 'button-row' },
          h('button', { class: 'button', type: 'button', onclick: () => dismiss() }, '取消'),
          h('button', { class: 'button', type: 'button', onclick: () => move(UNFILED) }, '移到未分类'),
          h('button', { class: 'button primary', type: 'button', onclick: () => {
            const target = fresh.value.trim() || select.value;
            if (!target && !folders.length) {
              setInlineStatus(status, '请选择一个文件夹，或输入新文件夹的名称', 'error');
              return;
            }
            move(target);
          } }, '移动')),
        'small',
        () => resolve(false));

      async function move(target) {
        try {
          if (target !== UNFILED && !folders.some((folder) => folder.name === target)) {
            await fetchJson('/api/inputs/folder/create', jsonOptions({ name: target }));
          }
          const result = await fetchJson('/api/inputs/move', jsonOptions({ ids: chosen.map((item) => item.id), folder: target }));
          selectionMode = false;
          clearSelection();
          await load();
          resolve(true);
          dismiss();
          toast(`已把 ${result.moved} 张图片移到“${folderName(target)}”。`, 'success');
        } catch (error) {
          setInlineStatus(status, errorText(error), 'error');
        }
      }
    });
  }

  // ---- Sending pictures --------------------------------------------------------------------

  /** Stores pictures on the phone without using them for a task. */
  async function send(fileList) {
    const files = Array.from(fileList || []);
    if (!files.length || sending) return;
    const pictures = files.filter(isPicture);
    const skipped = files.length - pictures.length;
    if (skipped) toast(`${skipped} 个文件不是 PNG / JPEG 图片，已跳过。`, 'error');
    sending = true;
    render();
    let saved = 0;
    let duplicates = 0;
    let filed = 0;
    const folder = inRealFolder() ? `&folder=${encodeURIComponent(currentFolder)}` : '';
    try {
      for (const file of pictures) {
        if (file.size > MAX_IMAGE_BYTES) {
          toast(`“${file.name}”超过 32 MiB，未保存。`, 'error');
          continue;
        }
        try {
          const result = await uploadWithProgress(`/api/inputs?name=${encodeURIComponent(file.name)}${folder}`, file);
          if (result && result.filed) filed += 1;
          else if (result && result.duplicate) duplicates += 1;
          else saved += 1;
        } catch (error) {
          toast(`“${file.name}”未能保存：${errorText(error)}`, 'error');
        }
      }
    } finally {
      sending = false;
    }
    await load();
    if (saved || duplicates || filed) {
      toast([
        saved ? `已把 ${saved} 张图片保存到手机` : '',
        filed ? `${filed} 张已在手机上，已移入“${destination()}”` : '',
        duplicates ? `${duplicates} 张已在手机上，未重复保存` : ''
      ].filter(Boolean).join('，').concat('。'), 'success', 7000);
    }
  }

  // ---- Choosing pictures from here ---------------------------------------------------------

  /**
   * Lets the person choose pictures that are already on the phone, for use in
   * a task. Resolves to the chosen pictures, oldest choice first, or to an
   * empty list when the dialog is closed without choosing.
   */
  function pick({ title = '从素材库选择', confirmLabel = '选择' } = {}) {
    return new Promise((resolve) => {
      const chosen = new Set();
      // Click order, so tasks run in the order the pictures were picked.
      const order = [];
      let folder = ALL;
      let listing = [];
      let fillSequence = 0;
      const select = h('select', { class: 'select', 'aria-label': '文件夹', onchange: async () => {
        folder = select.value;
        await fill();
      } });
      const grid = h('div', { class: 'history-grid selecting picker-grid' });
      // The wrapper scrolls. A grid with a height limit of its own squeezes its rows.
      const scroller = h('div', { class: 'picker-scroll' }, grid);
      const note = h('span', { class: 'field-hint' });
      const confirm = h('button', { class: 'button primary', type: 'button' }, confirmLabel);
      const draw = () => {
        grid.replaceChildren(...listing.map((item) => makeTile(item, {
          isSelected: chosen.has(item.id),
          checkable: true,
          onActivate: (element) => {
            if (chosen.has(item.id)) {
              chosen.delete(item.id);
              order.splice(order.indexOf(item.id), 1);
            } else {
              chosen.add(item.id);
              order.push(item.id);
            }
            element.classList.toggle('selected', chosen.has(item.id));
            drawChrome();
          }
        })));
        drawChrome();
      };
      const drawChrome = () => {
        confirm.disabled = chosen.size === 0;
        note.textContent = chosen.size
          ? `已选择 ${chosen.size} 张`
          : (listing.length ? `共 ${listing.length} 张，点击选择` : '这里还没有图片');
      };
      const fill = async () => {
        const sequence = ++fillSequence;
        grid.replaceChildren(h('div', { class: 'result-placeholder', text: '正在读取…' }));
        try {
          const data = await fetchJson(`/api/inputs${folderQuery(folder)}`);
          if (sequence !== fillSequence) return;
          select.replaceChildren(
            h('option', { value: ALL, text: `全部（${data.all_count}）` }),
            h('option', { value: UNFILED, text: `未分类（${data.unfiled_count}）` }),
            ...(data.folders || []).map((entry) => h('option', { value: entry.name, text: entry.name })));
          select.value = folder;
          listing = data.items || [];
          draw();
        } catch (error) {
          if (sequence !== fillSequence) return;
          grid.replaceChildren(h('div', { class: 'result-placeholder', text: errorText(error) }));
        }
      };
      const dismiss = openModal(
        title,
        h('div', { class: 'item-body' },
          h('div', { class: 'field' }, h('div', { class: 'field-head' }, h('label', { class: 'label', text: '文件夹' })), select),
          scroller),
        h('div', { class: 'button-row' },
          note,
          h('button', { class: 'button', type: 'button', onclick: () => dismiss() }, '取消'),
          confirm),
        'picker',
        () => resolve([]));
      confirm.addEventListener('click', () => {
        const byId = new Map(listing.map((item) => [item.id, item]));
        const result = order.map((id) => byId.get(id)).filter(Boolean);
        resolve(result);
        dismiss();
      });
      fill();
    });
  }

  function init() {
    $('inputsRefresh').addEventListener('click', () => load());
    $('inputsFolder').addEventListener('change', () => {
      currentFolder = $('inputsFolder').value;
      if (selectionMode) {
        selectionMode = false;
        clearSelection();
      }
      load();
    });
    $('inputsFolderNew').addEventListener('click', createFolder);
    $('inputsFolderRename').addEventListener('click', renameFolder);
    $('inputsFolderDelete').addEventListener('click', deleteFolder);
    $('inputsFileInput').addEventListener('change', (event) => {
      send(event.target.files);
      event.target.value = '';
    });
    const drop = $('inputsDrop');
    // Without this the browser opens a dropped picture in place of the page.
    ['dragenter', 'dragover'].forEach((name) => drop.addEventListener(name, (event) => {
      event.preventDefault();
      drop.classList.add('drag');
    }));
    ['dragleave', 'drop'].forEach((name) => drop.addEventListener(name, (event) => {
      event.preventDefault();
      drop.classList.remove('drag');
    }));
    drop.addEventListener('drop', (event) => send(event.dataTransfer && event.dataTransfer.files));
    $('inputsKeep').addEventListener('change', async () => {
      const keep = $('inputsKeep').checked;
      try {
        await fetchJson('/api/settings', jsonOptions({ keep_web_inputs: keep }));
        toast(keep ? '任务上传的参考图会保存到手机。' : '任务上传的参考图不再保存到手机。', 'success');
      } catch (error) {
        $('inputsKeep').checked = !keep;
        toast(`无法保存设置：${errorText(error)}`, 'error');
      }
    });
    $('inputsSelectToggle').addEventListener('click', () => {
      selectionMode = !selectionMode;
      if (!selectionMode) clearSelection();
      render();
    });
    onViewEnter('inputs', () => {
      if (!items.length || Date.now() - loadedAt > 15000) load();
    });
  }

  return { init, reload: load, pick };
})();
