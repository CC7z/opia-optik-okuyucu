/** Google Forms importer workspace (.csv, .tsv, .xlsx, .csv.zip). */

import { apiFetch, escapeHtml, showToast, triggerDownload } from './api.js';

export function initGForms(schema, onDataChanged) {
  let currentPreview = null;
  let currentMapping = {};

  const els = {
    dropzone: document.getElementById('gforms-dropzone'),
    fileInput: document.getElementById('gforms-file-input'),
    btnBrowse: document.getElementById('btn-gforms-browse'),
    btnSampleCsv: document.getElementById('btn-download-sample-csv'),
    previewArea: document.getElementById('gforms-preview-area'),
    fileTitle: document.getElementById('gforms-file-title'),
    summaryText: document.getElementById('gforms-summary-text'),
    missingWarning: document.getElementById('gforms-missing-warning'),
    mappingBody: document.getElementById('gforms-mapping-body'),
    previewHead: document.getElementById('gforms-preview-head'),
    previewBody: document.getElementById('gforms-preview-body'),
    chkSkipDups: document.getElementById('chk-skip-dups'),
    batchName: document.getElementById('gforms-batch-name'),
    btnCommit: document.getElementById('btn-gforms-commit'),
  };

  if (els.btnSampleCsv) {
    els.btnSampleCsv.addEventListener('click', (e) => {
      if (window.AndroidNative) {
        e.preventDefault();
        triggerDownload('/api/import/google-forms/sample-csv', 'opia_google_forms_ornek.csv');
      }
    });
  }

  els.btnBrowse.addEventListener('click', () => els.fileInput.click());
  els.fileInput.addEventListener('change', (e) => {
    if (e.target.files?.[0]) uploadFile(e.target.files[0]);
    e.target.value = '';
  });
  ['dragenter', 'dragover'].forEach((ev) => {
    els.dropzone.addEventListener(ev, (e) => {
      e.preventDefault();
      els.dropzone.classList.add('dragover');
    });
  });
  ['dragleave', 'drop'].forEach((ev) => {
    els.dropzone.addEventListener(ev, (e) => {
      e.preventDefault();
      els.dropzone.classList.remove('dragover');
    });
  });
  els.dropzone.addEventListener('drop', (e) => {
    const f = e.dataTransfer?.files?.[0];
    if (f) uploadFile(f);
  });

  async function uploadFile(file) {
    els.btnBrowse.disabled = true;
    try {
      const fd = new FormData();
      fd.append('file', file);
      const data = await apiFetch('/api/import/google-forms/preview', { method: 'POST', body: fd });
      currentPreview = data;
      currentMapping = { ...(data.column_mapping || {}) };
      renderPreview();
      showToast(`${data.filename} analiz edildi (${data.total_rows} satır).`, 'ok');
    } catch (err) {
      showToast(err.message, 'error');
    } finally {
      els.btnBrowse.disabled = false;
    }
  }

  function targetOptionsHtml(selectedVal) {
    const opts = [
      `<option value="" ${!selectedVal ? 'selected' : ''}>— Atla (İçe aktarma) —</option>`,
      `<option value="timestamp" ${selectedVal === 'timestamp' ? 'selected' : ''}>Zaman Damgası</option>`,
    ];
    for (const q of schema.questions) {
      const label = `${q.id.toUpperCase()} — ${q.short_label || q.label.slice(0, 48)}`;
      opts.push(`<option value="${q.id}" ${selectedVal === q.id ? 'selected' : ''}>${escapeHtml(label)}</option>`);
    }
    return opts.join('');
  }

  function renderPreview() {
    if (!currentPreview) return;
    els.previewArea.classList.remove('hidden');
    els.fileTitle.textContent = currentPreview.filename;
    const declTxt = currentPreview.declined_count
      ? ` · ${currentPreview.declined_count} katılmak istemeyen (otomatik silinecek)`
      : '';
    els.summaryText.textContent = `${currentPreview.total_rows} satır bulundu · ${currentPreview.mapped_question_count}/27 soru eşleşti · ${currentPreview.duplicate_count} olası tekrar${declTxt}`;
    if (!els.batchName.value) els.batchName.value = currentPreview.filename.replace(/\.[^.]+$/, '');

    const missing = currentPreview.missing_questions || [];
    els.missingWarning.classList.toggle('hidden', missing.length === 0);
    if (missing.length) {
      els.missingWarning.textContent = `Otomatik eşleşmeyen sorular: ${missing.map((m) => m.toUpperCase()).join(', ')}. Gerekirse tablodan elle seçin.`;
    }

    els.mappingBody.innerHTML = currentPreview.columns
      .map((c) => {
        const mapped = currentMapping[String(c.index)] || '';
        const conf = c.confidence || 0;
        const badgeCls = !mapped ? 'pill-neutral' : conf >= 80 ? 'pill-ok' : conf >= 60 ? 'pill-warn' : 'pill-danger';
        const sampleStr = (c.samples || []).map((s) => escapeHtml(String(s).slice(0, 32))).join(' · ');
        return `
          <tr>
            <td style="max-width:340px;">${escapeHtml(c.header)}</td>
            <td class="muted small" style="max-width:220px;">${sampleStr || '—'}</td>
            <td>
              <select class="gf-map-sel" data-col="${c.index}" style="max-width:260px;">
                ${targetOptionsHtml(mapped)}
              </select>
            </td>
            <td><span class="pill ${badgeCls}">${mapped ? `%${conf}` : 'Atlandı'}</span></td>
          </tr>`;
      })
      .join('');

    els.mappingBody.querySelectorAll('.gf-map-sel').forEach((sel) => {
      sel.addEventListener('change', () => {
        const col = sel.dataset.col;
        if (sel.value) currentMapping[col] = sel.value;
        else delete currentMapping[col];
      });
    });

    // 5-row preview table (key fields)
    const cols = ['q1', 'q2', 'q3', 'q4', 'q5', 'p1', 'p4', 'p7', 'p10', 's1', 's2'];
    els.previewHead.innerHTML = `<tr><th>Durum</th>${cols.map((k) => `<th>${k.toUpperCase()}</th>`).join('')}</tr>`;
    els.previewBody.innerHTML = (currentPreview.preview_rows || [])
      .map((r) => {
        const badge = r.is_declined
          ? '<span class="pill pill-danger">Reddedildi (Silinir)</span>'
          : r.is_duplicate
            ? '<span class="pill pill-warn">Tekrar</span>'
            : '<span class="pill pill-ok">Yeni</span>';
        const tds = cols
          .map((k) => {
            const v = r.answers[k];
            const txt = Array.isArray(v) ? v.join(', ') : v ?? '—';
            return `<td class="small" style="max-width:130px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;" title="${escapeHtml(txt)}">${escapeHtml(txt)}</td>`;
          })
          .join('');
        return `<tr><td>${badge}</td>${tds}</tr>`;
      })
      .join('');
  }

  els.btnCommit.addEventListener('click', async () => {
    if (!currentPreview) return;
    els.btnCommit.disabled = true;
    try {
      const res = await apiFetch('/api/import/google-forms/commit', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          import_token: currentPreview.import_token,
          column_mapping: currentMapping,
          skip_duplicates: els.chkSkipDups.checked,
          batch_name: els.batchName.value.trim() || currentPreview.filename,
        }),
      });
      const declMsg = res.skipped_declined ? `, ${res.skipped_declined} katılmak istemeyen otomatik silindi` : '';
      showToast(
        `${res.inserted_count} kayıt eklendi (${res.skipped_duplicates} tekrar atlandı${declMsg}).`,
        'ok'
      );
      currentPreview = null;
      els.previewArea.classList.add('hidden');
      onDataChanged();
    } catch (err) {
      showToast(err.message, 'error');
    } finally {
      els.btnCommit.disabled = false;
    }
  });
}
