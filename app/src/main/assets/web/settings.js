'use strict';

// The settings view: the app's own settings, written straight to the device.
// Changes are collected here and sent together on "保存修改".

const Settings = (() => {
  let data = null;
  let fetchedAt = 0;
  let fetching = null;
  let storageTimer = null;
  const pending = {};

  const SWITCHES = [
    ['use_img2img', 'img2img', '开启 img2img 功能，如果你不需要或遇到问题请关闭。关闭后 SDXL 宽高比和 UltraFix 将无法使用。下次加载模型时生效。'],
    ['show_diffusion_process', '显示生成过程（手机端）', '在手机上显示扩散的中间步骤，会降低生成速度。网页端的队列始终显示预览。'],
    ['enable_log_capture', '收集日志', '运行模型时收集应用日志，退出后展示。'],
    ['enable_tag_autocomplete', 'Tag 联想', '在手机上输入提示词时联想并纠正 tag。'],
    ['sdxl_lowram', 'SDXL 低内存模式', '仅 SDXL 生效：按需加载每个模型，用完即释放。小于 16GB 内存的设备建议开启。下次加载模型时生效。'],
    ['anima_lowram', 'Anima 低内存模式', '仅 Anima 生效：按需加载每个模型，用完即释放。下次加载模型时生效。'],
    ['anima_seq_dit', 'Anima DiT 轮流加载', '仅在 Anima 低内存模式下生效：不再让 DiT 的两块同时驻留内存。每步速度会变慢。'],
    ['listen_on_all_addresses', '允许局域网访问（端口 8081）', '允许同一网络下的其他设备直接访问生成后端。关闭则只接受本机访问。它只能在这里关闭；开启请在手机上操作。'],
    ['keep_web_inputs', '保存网页上传的参考图', '任务上传的基础图、遮罩和参考图保存在手机的“素材库”里，可以取回、再次使用或删除。']
  ];
  const SOURCES = [
    ['huggingface', 'Hugging Face', 'https://huggingface.co/'],
    ['hf-mirror', 'hf-mirror', 'https://hf-mirror.com/'],
    ['custom', '自定义', null]
  ];
  const PRESET_NAMES = { TANGERINE: '暖橙', FOREST: '森林', OCEAN: '海洋', AMBER: '琥珀' };
  const DARK_NAMES = { SYSTEM: '跟随系统', LIGHT: '浅色', DARK: '深色' };
  const LOCATION_NAMES = { internal: '应用存储', downloads: 'Download/LocalDream' };
  const LOCATION_HINTS = {
    internal: '仅 Local Dream 可访问，卸载应用时会被删除。',
    downloads: '文件管理器可见，卸载后保留。需要“所有文件访问权限”，只能在手机上授予。'
  };

  /** The current settings; the cached copy is re-read when it is ten seconds old. */
  async function get() {
    if (data && Date.now() - fetchedAt < 10000) return data;
    if (!fetching) {
      fetching = fetchJson('/api/settings')
        .then((fresh) => {
          data = fresh;
          fetchedAt = Date.now();
          return fresh;
        })
        .finally(() => { fetching = null; });
    }
    return fetching;
  }

  // A value the user changed but did not save yet wins over the stored one.
  function value(key, fallback) {
    return Object.prototype.hasOwnProperty.call(pending, key) ? pending[key] : fallback;
  }

  function set(key, next) {
    pending[key] = next;
    updateSaveButton();
  }

  function updateSaveButton() {
    $('settingsSave').disabled = Object.keys(pending).length === 0;
  }

  function switchControl(key, checked, disabled) {
    return h('label', { class: 'switch' },
      h('input', { type: 'checkbox', checked, disabled, onchange: (event) => set(key, event.target.checked) }),
      h('span'));
  }

  function row(title, hint, control) {
    return h('div', { class: 'switch-row' },
      h('div', { class: 'item-body' }, h('div', { class: 'item-title', text: title }), hint ? h('div', { class: 'item-desc', text: hint }) : null),
      h('div', { class: 'inline-fields' }, control));
  }

  function card(title, description, body) {
    return h('section', { class: 'card' },
      h('div', { class: 'card-head' }, h('div', { class: 'card-title-wrap' }, h('div', {},
        h('h2', { text: title }),
        description ? h('p', { class: 'card-description', text: description }) : null))),
      h('div', { class: 'card-body' }, body));
  }

  function downloadCard() {
    const download = data.download;
    const source = value('download_source', download.source);
    const url = value('base_url', download.base_url);
    return card('下载源', '模型和放大模型的下载地址', h('div', { class: 'item-body' },
      h('div', { class: 'segmented', role: 'group', 'aria-label': '下载源' }, SOURCES.map(([id, label, preset]) => h('button', {
        type: 'button', 'aria-pressed': source === id ? 'true' : 'false',
        // A preset brings its own address; "custom" keeps the one shown.
        onclick: () => { set('download_source', id); set('base_url', preset || url); render(); }
      }, label))),
      h('div', { class: 'field', hidden: source !== 'custom' },
        h('div', { class: 'field-head' }, h('label', { class: 'label', text: '自定义下载地址' }), h('span', { class: 'field-hint', text: '以 / 结尾的文件夹地址' })),
        h('input', {
          class: 'input', type: 'url', value: url, placeholder: 'https://example.com/', 'aria-label': '自定义下载地址',
          oninput: (event) => set('base_url', event.target.value.trim())
        })),
      h('div', { class: 'item-meta', text: `当前地址：${download.base_url}` })));
  }

  function featuresCard() {
    const features = data.features;
    const rows = SWITCHES.map(([key, title, hint]) => row(title, hint,
      // Opening the unauthenticated port stays a decision made on the phone.
      switchControl(key, value(key, features[key]), key === 'listen_on_all_addresses' && features[key])));
    if (value('show_diffusion_process', features.show_diffusion_process)) {
      rows.push(row('预览步长', '每隔多少步刷新一次手机上的预览。', h('input', {
        class: 'input', type: 'number', min: '1', max: '10', step: '1', 'aria-label': '预览步长',
        value: value('show_diffusion_stride', features.show_diffusion_stride),
        oninput: (event) => set('show_diffusion_stride', Number(event.target.value))
      })));
    }
    rows.push(row('批量任务间隔', '批量生成时每完成一张后暂停的秒数，用于给设备降温。手机端和网页端的队列共用。', [
      h('input', {
        class: 'input', type: 'number', min: '0', max: String(features.max_batch_rest_seconds || 3600), step: '1',
        'aria-label': '批量任务间隔（秒）', value: value('batch_rest_seconds', features.batch_rest_seconds),
        oninput: (event) => set('batch_rest_seconds', Number(event.target.value))
      }),
      h('span', { class: 'field-hint', text: '秒' })
    ]));
    return card('功能设置', '与应用内“设置”页的功能开关相同', h('div', { class: 'switch-list' }, rows));
  }

  function appearanceCard() {
    const appearance = data.appearance;
    const preset = value('theme_preset', appearance.preset);
    const darkMode = value('dark_mode', appearance.dark_mode);
    return card('应用外观（手机端）', 'LocalDream 应用在手机上的配色，不是本网页的主题', h('div', { class: 'switch-list' },
      row('动态颜色',
        appearance.dynamic_supported
          ? '跟随系统壁纸取色（Android 12+）。关闭后使用下方选择的配色主题。'
          : '此设备不支持动态颜色。',
        switchControl('dynamic_color', value('dynamic_color', appearance.dynamic_color), !appearance.dynamic_supported)),
      row('配色主题', '关闭动态颜色后生效。回到手机应用时更新。', h('select', {
        class: 'select', 'aria-label': '配色主题', onchange: (event) => set('theme_preset', event.target.value)
      }, appearance.presets.map((name) => h('option', { value: name, text: PRESET_NAMES[name] || name, selected: name === preset })))),
      row('深色模式', '手机应用的深浅色偏好。回到手机应用时更新。', h('select', {
        class: 'select', 'aria-label': '深色模式', onchange: (event) => set('dark_mode', event.target.value)
      }, appearance.dark_modes.map((name) => h('option', { value: name, text: DARK_NAMES[name] || name, selected: name === darkMode }))))));
  }

  async function moveModels(target) {
    const storage = data.storage;
    if (!(await confirmDialog('移动模型？', `将把 ${formatBytes(storage.model_bytes)} 的模型和 Embedding 移动到 ${LOCATION_NAMES[target]}。完成前请保持手机上的 Local Dream 打开。`, '移动'))) return;
    try {
      await fetchJson('/api/storage/move', jsonOptions({ to: target }));
      toast('已开始移动模型。', 'success');
      await refresh();
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  function storageCard() {
    const storage = data.storage;
    if (!storage.choice_shown) {
      return card('模型存储位置', '模型与 Embedding 保存在哪里',
        h('div', { class: 'empty-state', text: `当前位于 ${LOCATION_NAMES[storage.location] || storage.location}（${storage.root}）。此版本不提供更换存储位置。` }));
    }
    const move = storage.move;
    const moving = Boolean(move && move.state === 'moving');
    const options = Object.keys(LOCATION_NAMES).map((location) => {
      const here = storage.location === location;
      // After an interrupted move either side is a valid target.
      const target = storage.pending_move ? storage.pending_move === location : !here;
      return h('div', { class: 'switch-row' },
        h('div', { class: 'item-body' },
          h('div', { class: 'item-title' }, h('span', { class: 'name', text: LOCATION_NAMES[location] }),
            here && !storage.pending_move ? badge('当前位置', 'ok') : null),
          h('div', { class: 'item-desc', text: LOCATION_HINTS[location] })),
        target ? h('button', {
          class: 'button small', type: 'button', disabled: moving,
          onclick: () => moveModels(location)
        }, storage.pending_move === location ? '继续移动到这里' : '移动到这里') : null);
    });
    const notes = [];
    if (storage.access_lost) {
      notes.push(h('div', { class: 'callout error' }, icon('i-alert'), h('span', { text: '“所有文件访问权限”已被关闭，无法读取 Download 文件夹中的模型。请在手机上重新授权。' })));
    } else if (storage.pending_move === 'downloads' || storage.location === 'internal') {
      // Download/LocalDream is where a move may be headed; say whether it can work.
      notes.push(h('div', { class: 'callout' }, icon('i-info'), h('span', { text: storage.all_files_access
        ? '已授予“所有文件访问权限”，可以移到 Download 文件夹。'
        : '移到 Download 文件夹需要“所有文件访问权限”，请先在手机上授予。' })));
    }
    if (storage.pending_move && !moving) {
      notes.push(h('div', { class: 'callout warn' }, icon('i-alert'), h('span', { text: '上一次移动没有完成，部分模型仍在另一个位置。选择一个位置完成移动，或把它们移回来。' })));
    }
    if (moving) {
      notes.push(h('div', { class: 'callout' }, h('span', { class: 'spinner' }),
        h('span', {}, '正在移动模型… ', h('strong', { text: `${formatBytes(move.done_bytes)} / ${formatBytes(move.total_bytes)}` }))));
    } else if (move && move.state === 'failed') {
      notes.push(h('div', { class: 'callout error' }, icon('i-alert'), h('span', { text: `上次移动失败：${move.message || '未知原因'}` })));
    }
    return card('模型存储位置', '模型与 Embedding 保存在哪里',
      h('div', {}, h('div', { class: 'switch-list' }, options), ...notes,
        h('div', { class: 'item-meta', style: 'padding:12px 16px 0', text: `当前目录：${storage.root} · 可用 ${formatBytes(storage.root_usable_bytes)} · 模型占用 ${formatBytes(storage.model_bytes)}` })));
  }

  function maintenanceCard() {
    const device = data.device;
    return card('数据与维护', '备份生成历史，清理不再需要的临时文件', h('div', { class: 'item-body' },
      h('div', { class: 'item-meta', text: `历史：全部 ${data.backup.total_count} 张（${formatBytes(data.backup.total_bytes)}）· 收藏 ${data.backup.favorite_count} 张（${formatBytes(data.backup.favorite_bytes)}）` }),
      data.inputs ? h('div', { class: 'item-meta', text: `参考图库：${data.inputs.count} 张（${formatBytes(data.inputs.bytes)}），在“素材库”页管理` }) : null,
      h('div', { class: 'button-row' },
        h('button', { class: 'button small', type: 'button', onclick: () => switchView('history') }, icon('i-list'), '前往历史页备份'),
        h('button', { class: 'button small', type: 'button', onclick: cleanTemp }, icon('i-trash'), `清理临时文件（${formatBytes(data.temp_bytes)}）`)),
      h('div', { class: 'item-meta', text: `${device.model} · ${device.soc} · Android ${device.android} · LocalDream ${device.version} · 已授权 ${device.web_clients} 台设备` })));
  }

  async function cleanTemp() {
    try {
      const result = await fetchJson('/api/maintenance/clean', jsonOptions({}));
      toast(result.freed_bytes > 0 ? `已清理 ${formatBytes(result.freed_bytes)} 临时文件。` : '没有可清理的临时文件。', 'success');
      await refresh();
    } catch (error) {
      toast(errorText(error), 'error');
    }
  }

  function render() {
    if (!data) return;
    $('settingsContent').replaceChildren(
      downloadCard(),
      featuresCard(),
      appearanceCard(),
      storageCard(),
      maintenanceCard());
    updateSaveButton();
    watchStorage();
  }

  async function refresh() {
    data = null;
    try {
      await get();
      render();
    } catch (error) {
      $('settingsContent').replaceChildren(h('div', { class: 'callout error span-2' }, icon('i-alert'),
        h('span', { text: `${errorText(error)}。点击“重新读取”重试。` })));
    }
  }

  async function save() {
    const keys = Object.keys(pending);
    if (!keys.length) return;
    $('settingsSave').disabled = true;
    try {
      data = await fetchJson('/api/settings', jsonOptions(pending));
      fetchedAt = Date.now();
      keys.forEach((key) => { delete pending[key]; });
      render();
      toast('设置已保存。', 'success');
    } catch (error) {
      toast(errorText(error), 'error');
    } finally {
      updateSaveButton();
    }
  }

  // A move of several gigabytes reports its progress on its own schedule.
  function watchStorage() {
    if (storageTimer) window.clearInterval(storageTimer);
    storageTimer = null;
    const move = data && data.storage && data.storage.move;
    if (!move || move.state !== 'moving') return;
    storageTimer = window.setInterval(async () => {
      try {
        data.storage = await fetchJson('/api/storage');
        if (views.current === 'settings') render();
      } catch (error) { /* The next tick asks again. */ }
      watchStorage();
    }, 2000);
  }

  function init() {
    $('settingsReload').addEventListener('click', () => {
      Object.keys(pending).forEach((key) => { delete pending[key]; });
      refresh();
    });
    $('settingsSave').addEventListener('click', save);
    onViewEnter('settings', async () => {
      if (!data || Date.now() - fetchedAt > 30000) await refresh();
    });
  }

  return { get, init };
})();
