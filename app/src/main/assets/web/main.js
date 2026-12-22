'use strict';

// Boot: the theme switch, the view tabs, and the start order of the views.

(function () {
  const STORAGE_KEY = 'localdream-theme';

  function applyTheme(theme) {
    document.documentElement.setAttribute('data-theme', theme);
    $('themeColorMeta').setAttribute('content', theme === 'light' ? '#f5f6f8' : '#0b0e13');
    $('themeToggle').setAttribute('aria-label', theme === 'light' ? '切换到深色主题' : '切换到浅色主题');
    $('themeToggle').setAttribute('title', theme === 'light' ? '切换到深色主题' : '切换到浅色主题');
  }

  // The head script already picked the theme; this keeps the browser chrome in step.
  applyTheme(document.documentElement.getAttribute('data-theme') === 'light' ? 'light' : 'dark');

  $('themeToggle').addEventListener('click', () => {
    const next = document.documentElement.getAttribute('data-theme') === 'light' ? 'dark' : 'light';
    applyTheme(next);
    try {
      window.localStorage.setItem(STORAGE_KEY, next);
    } catch (error) {
      // Storage is unavailable: the choice lasts for this page only.
    }
  });

  document.querySelectorAll('#viewTabs .tab').forEach((tab) => {
    tab.addEventListener('click', () => switchView(tab.dataset.view));
  });

  updateControlStates();
  refreshDeviceStatus();
  window.setInterval(refreshDeviceStatus, 2000);
  History.init();
  Settings.init();
  Batch.init();
  Upscale.init();
  Inputs.init();
  loadCatalog();
})();
