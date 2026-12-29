/** Application entry point: loads schema, wires tabs, modals, and cross-workspace refresh. */

import { apiFetch, showToast } from './api.js';
import { initGForms } from './gforms.js';
import { initRecords } from './records.js';
import { initScanner } from './scanner.js';
import { initStats } from './stats.js';

async function bootstrap() {
  let schema;
  try {
    schema = await apiFetch('/api/schema');
  } catch (err) {
    showToast(`Sunucu şeması yüklenemedi: ${err.message}`, 'error');
    return;
  }

  let statsCtrl;
  let recordsCtrl;

  const onDataChanged = () => {
    recordsCtrl?.refreshBadge();
    if (document.getElementById('tab-stats').classList.contains('active')) statsCtrl?.refresh();
    if (document.getElementById('tab-records').classList.contains('active')) recordsCtrl?.refresh();
  };

  initScanner(schema, onDataChanged);
  initGForms(schema, onDataChanged);
  statsCtrl = initStats(schema, onDataChanged);
  recordsCtrl = initRecords(schema, onDataChanged);
  recordsCtrl.refreshBadge();

  // Tab switching
  const tabs = document.querySelectorAll('.nav-tab');
  const panels = document.querySelectorAll('.tab-panel');
  tabs.forEach((tab) => {
    tab.addEventListener('click', () => {
      const target = tab.dataset.tab;
      tabs.forEach((t) => {
        const active = t === tab;
        t.classList.toggle('active', active);
        t.setAttribute('aria-selected', String(active));
      });
      panels.forEach((p) => p.classList.toggle('active', p.id === `tab-${target}`));
      if (target === 'stats') statsCtrl.refresh();
      if (target === 'records') recordsCtrl.refresh();
    });
  });

  // Generic modal close handlers
  document.querySelectorAll('[data-close-modal]').forEach((el) => {
    el.addEventListener('click', () => {
      document.getElementById(el.dataset.closeModal)?.classList.add('hidden');
    });
  });
}

bootstrap();
