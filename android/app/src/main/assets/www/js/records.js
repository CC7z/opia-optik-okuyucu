/** Kayıtlar workspace: searchable/filterable responses table, detail/edit modal, delete & bulk delete. */

import { apiFetch, escapeHtml, showToast, sourceLabel } from './api.js';

export function initRecords(schema, onDataChanged) {
  let records = [];
  let selectedIds = new Set();
  let editingRecord = null;
  let editingAnswers = {};

  const els = {
    search: document.getElementById('rec-search'),
    sourceFilter: document.getElementById('rec-source-filter'),
    btnBulkDelete: document.getElementById('btn-bulk-delete'),
    selectAll: document.getElementById('rec-select-all'),
    tbody: document.getElementById('records-table-body'),
    empty: document.getElementById('records-empty'),
    badge: document.getElementById('records-count-badge'),
    modal: document.getElementById('record-modal'),
    modalTitle: document.getElementById('record-modal-title'),
    modalSub: document.getElementById('record-modal-sub'),
    modalBody: document.querySelector('.record-modal-body'),
    modalVisual: document.getElementById('record-modal-visual'),
    modalImg: document.getElementById('record-modal-img'),
    modalEditor: document.getElementById('record-modal-editor'),
    btnDelete: document.getElementById('btn-record-delete'),
    btnSave: document.getElementById('btn-record-save'),
  };

  let searchTimer = null;
  els.search.addEventListener('input', () => {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => refresh(), 200);
  });
  els.sourceFilter.addEventListener('change', () => refresh());

  els.selectAll.addEventListener('change', () => {
    selectedIds = els.selectAll.checked ? new Set(records.map((r) => r.id)) : new Set();
    renderTable();
  });

  els.btnBulkDelete.addEventListener('click', async () => {
    if (!selectedIds.size) return;
    try {
      const res = await apiFetch('/api/responses/bulk-delete', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ ids: Array.from(selectedIds) }),
      });
      selectedIds.clear();
      els.selectAll.checked = false;
      showToast(`${res.deleted_count} kayıt silindi.`, 'ok');
      onDataChanged();
    } catch (err) {
      showToast(err.message, 'error');
    }
  });

  async function refreshBadge() {
    try {
      const data = await apiFetch('/api/responses');
      els.badge.textContent = String(data.total);
    } catch {
      /* silent */
    }
  }

  async function refresh() {
    const p = new URLSearchParams();
    p.set('source', els.sourceFilter.value);
    if (els.search.value.trim()) p.set('search', els.search.value.trim());
    try {
      const data = await apiFetch(`/api/responses?${p.toString()}`);
      records = data.items || [];
      refreshBadge();
      renderTable();
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  function renderTable() {
    els.empty.classList.toggle('hidden', records.length > 0);
    els.btnBulkDelete.classList.toggle('hidden', selectedIds.size === 0);
    els.btnBulkDelete.textContent = `Seçilenleri Sil (${selectedIds.size})`;

    els.tbody.innerHTML = records
      .map((r) => {
        const a = r.answers || {};
        const checked = selectedIds.has(r.id) ? 'checked' : '';
        const srcCls = r.source === 'google_forms' ? 'pill-accent' : 'pill-neutral';
        const consentCls = r.consent === 'Evet, onaylıyorum.' ? 'pill-ok' : 'pill-warn';
        const consentTxt = r.consent === 'Evet, onaylıyorum.' ? 'Evet' : r.consent === 'Hayır, katılmak istemiyorum.' ? 'Hayır' : '—';
        const summary = [a.q2, a.q3, a.q4].filter(Boolean).join(' · ') || '—';
        const dt = (r.created_at || '').slice(0, 16).replace('T', ' ');
        return `
          <tr>
            <td><input type="checkbox" class="rec-chk" data-id="${r.id}" ${checked} /></td>
            <td><span class="pill ${srcCls}">${escapeHtml(sourceLabel(r.source))}</span></td>
            <td>
              <div style="font-weight:500;">${escapeHtml(r.source_file || '—')}</div>
              <div class="muted small">${escapeHtml(r.batch_name || '')}</div>
            </td>
            <td class="mono-xs muted">${dt}</td>
            <td><span class="pill ${consentCls}">${consentTxt}</span></td>
            <td class="small">${escapeHtml(summary)}</td>
            <td class="mono-xs">${r.pedagogic_mean !== null && r.pedagogic_mean !== undefined ? r.pedagogic_mean.toFixed(2) : '—'}</td>
            <td class="mono-xs"><strong>${r.sus_score !== null && r.sus_score !== undefined ? r.sus_score.toFixed(1) : '—'}</strong></td>
            <td style="text-align:right;white-space:nowrap;">
              <button type="button" class="btn btn-secondary btn-xs rec-edit-btn" data-id="${r.id}">Düzenle</button>
            </td>
          </tr>`;
      })
      .join('');

    els.tbody.querySelectorAll('.rec-chk').forEach((chk) => {
      chk.addEventListener('change', () => {
        if (chk.checked) selectedIds.add(chk.dataset.id);
        else selectedIds.delete(chk.dataset.id);
        els.btnBulkDelete.classList.toggle('hidden', selectedIds.size === 0);
        els.btnBulkDelete.textContent = `Seçilenleri Sil (${selectedIds.size})`;
      });
    });

    els.tbody.querySelectorAll('.rec-edit-btn').forEach((btn) => {
      btn.addEventListener('click', () => openEditModal(btn.dataset.id));
    });
  }

  async function openEditModal(id) {
    try {
      const rec = await apiFetch(`/api/responses/${id}`);
      editingRecord = rec;
      editingAnswers = JSON.parse(JSON.stringify(rec.answers || {}));
      els.modalTitle.textContent = rec.source_file || 'Kayıt Detayı';
      els.modalSub.textContent = `${sourceLabel(rec.source)} · SUS: ${rec.sus_score ?? '—'} · Kısım 2: ${rec.pedagogic_mean ?? '—'}`;
      const hasImg = Boolean(rec.warped_image);
      els.modalVisual.classList.toggle('hidden', !hasImg);
      els.modalBody.classList.toggle('no-visual', !hasImg);
      if (hasImg) els.modalImg.src = rec.warped_image;
      renderModalEditor();
      els.modal.classList.remove('hidden');
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  function renderModalEditor() {
    const html = schema.questions
      .map((q) => {
        const ans = editingAnswers[q.id];
        let chips = '';
        if (q.type === 'likert') {
          chips = `<div class="likert-chips">${q.options
            .map((opt) => `<button type="button" class="opt-chip ${Number(ans) === opt ? 'selected' : ''}" data-qid="${q.id}" data-val="${opt}" data-isnum="1">${opt}</button>`)
            .join('')}</div>`;
        } else {
          chips = `<div class="opt-chips">${q.options
            .map((opt) => `<button type="button" class="opt-chip ${Array.isArray(ans) ? ans.includes(opt) ? 'selected' : '' : ans === opt ? 'selected' : ''}" data-qid="${q.id}" data-val="${escapeHtml(opt)}">${escapeHtml(opt)}</button>`)
            .join('')}</div>`;
        }
        return `
          <div class="q-row">
            <div class="q-row-top">
              <div class="q-row-label"><strong>${q.id.toUpperCase()}</strong>${escapeHtml(q.short_label || q.label)}</div>
            </div>
            ${chips}
          </div>`;
      })
      .join('');
    els.modalEditor.innerHTML = html;
    els.modalEditor.querySelectorAll('.opt-chip').forEach((btn) => {
      btn.addEventListener('click', () => {
        const qid = btn.dataset.qid;
        const val = btn.dataset.isnum === '1' ? Number(btn.dataset.val) : btn.dataset.val;
        const q = schema.questions.find((z) => z.id === qid);
        if (q.type === 'multi') {
          const arr = Array.isArray(editingAnswers[qid]) ? editingAnswers[qid].slice() : [];
          const p = arr.indexOf(val);
          if (p >= 0) arr.splice(p, 1);
          else arr.push(val);
          editingAnswers[qid] = arr;
        } else {
          editingAnswers[qid] = editingAnswers[qid] === val ? null : val;
        }
        renderModalEditor();
      });
    });
  }

  els.btnSave.addEventListener('click', async () => {
    if (!editingRecord) return;
    try {
      await apiFetch(`/api/responses/${editingRecord.id}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ answers: editingAnswers }),
      });
      els.modal.classList.add('hidden');
      showToast('Kayıt güncellendi.', 'ok');
      onDataChanged();
    } catch (err) {
      showToast(err.message, 'error');
    }
  });

  els.btnDelete.addEventListener('click', async () => {
    if (!editingRecord) return;
    try {
      await apiFetch(`/api/responses/${editingRecord.id}`, { method: 'DELETE' });
      els.modal.classList.add('hidden');
      showToast('Kayıt silindi.', 'ok');
      onDataChanged();
    } catch (err) {
      showToast(err.message, 'error');
    }
  });

  return { refresh, refreshBadge };
}
