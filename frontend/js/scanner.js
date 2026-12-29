/** Optik Okuma workspace: multi-file/PDF upload, batch queue, interactive SVG overlay, manual 4-corner modal. */

import {
  DECLINED_CONSENT,
  analyzeQualityClient,
  apiFetch,
  classifyBoxesClient,
  computePedagogicMeanClient,
  computeSusClient,
  escapeHtml,
  showToast,
} from './api.js';

export function initScanner(schema, onDataChanged) {
  const state = {
    sourceType: 'optik_fotograf',
    queue: [], // each item: scan payload + { saved: bool, edited: bool }
    activeIdx: -1,
    zoom: 1,
    showOverlay: true,
    threshold: schema.default_threshold ?? 0.12,
    manualCorners: [],
    dragIdx: -1,
    activeAbort: null,
    isNativeStreaming: false,
  };

  const els = {
    modePhoto: document.getElementById('mode-photo'),
    modeScan: document.getElementById('mode-scan'),
    dropzone: document.getElementById('omr-dropzone'),
    fileInput: document.getElementById('omr-file-input'),
    camInput: document.getElementById('omr-camera-input'),
    btnBrowse: document.getElementById('btn-omr-browse'),
    btnCamera: document.getElementById('btn-omr-camera'),
    btnDemoFilled: document.getElementById('btn-demo-filled'),
    btnDemoBlank: document.getElementById('btn-demo-blank'),
    chkAutoCommit: document.getElementById('chk-auto-commit'),
    progress: document.getElementById('omr-progress'),
    progressText: document.getElementById('omr-progress-text'),
    progressBar: document.getElementById('omr-progress-bar'),
    progressStats: document.getElementById('omr-progress-stats'),
    btnCancelScan: document.getElementById('btn-cancel-scan'),
    batchSection: document.getElementById('omr-batch-section'),
    batchSummary: document.getElementById('omr-batch-summary'),
    batchName: document.getElementById('omr-batch-name'),
    btnSaveAllClean: document.getElementById('btn-save-all-clean'),
    btnClearQueue: document.getElementById('btn-clear-queue'),
    queueStrip: document.getElementById('omr-queue-strip'),
    btnZoomOut: document.getElementById('btn-zoom-out'),
    btnZoomIn: document.getElementById('btn-zoom-in'),
    zoomReadout: document.getElementById('zoom-readout'),
    chkOverlay: document.getElementById('chk-overlay'),
    btnRotate90: document.getElementById('btn-rotate-90'),
    btnManualCorners: document.getElementById('btn-manual-corners'),
    sliderThreshold: document.getElementById('slider-threshold'),
    thresholdValue: document.getElementById('threshold-value'),
    alignWarnings: document.getElementById('align-warnings'),
    visualCanvas: document.getElementById('visual-canvas'),
    warpedImg: document.getElementById('warped-form-img'),
    svgOverlay: document.getElementById('omr-svg-overlay'),
    filename: document.getElementById('inspector-filename'),
    alignMeta: document.getElementById('inspector-align-meta'),
    pedMean: document.getElementById('inspector-ped-mean'),
    susScore: document.getElementById('inspector-sus-score'),
    consentAlert: document.getElementById('inspector-consent-alert'),
    qualityAlert: document.getElementById('inspector-quality-alert'),
    statusPills: document.getElementById('inspector-status-pills'),
    questionsHost: document.getElementById('inspector-questions'),
    btnSaveCurrent: document.getElementById('btn-save-current'),
    // Corners modal
    cornersModal: document.getElementById('corners-modal'),
    cornersImg: document.getElementById('corners-orig-img'),
    cornersSvg: document.getElementById('corners-svg'),
    btnCornersReset: document.getElementById('btn-corners-reset'),
    btnCornersApply: document.getElementById('btn-corners-apply'),
  };

  els.sliderThreshold.value = String(state.threshold);
  els.thresholdValue.textContent = state.threshold.toFixed(2);

  function setBusy(busy, msg = 'Formlar hizalanıyor ve okunuyor...', canCancel = false) {
    els.progress.classList.toggle('hidden', !busy);
    els.progressText.textContent = msg;
    if (!busy) {
      if (els.progressBar) els.progressBar.style.width = '0%';
      if (els.progressStats) els.progressStats.innerHTML = '';
    }
    if (els.btnCancelScan) {
      els.btnCancelScan.classList.toggle('hidden', !busy || !canCancel);
      els.btnCancelScan.disabled = false;
      els.btnCancelScan.textContent = 'Durdur';
    }
    els.btnBrowse.disabled = busy;
    els.btnCamera.disabled = busy;
    els.btnDemoFilled.disabled = busy;
    els.btnDemoBlank.disabled = busy;
  }

  function renderProgressStats(ev) {
    if (!els.progressStats) return;
    const parts = [];
    if (ev.processed_pages != null) parts.push(`<span>İşlenen: <strong>${ev.processed_pages}</strong></span>`);
    if (ev.auto_saved > 0) parts.push(`<span class="st-ok">Oto Kayıt: ${ev.auto_saved}</span>`);
    if (ev.queued_pages > 0) parts.push(`<span class="st-warn">İnceleme Kuyruğu: ${ev.queued_pages}</span>`);
    if (ev.auto_declined > 0) parts.push(`<span class="st-danger">Rıza Reddi (Silindi): ${ev.auto_declined}</span>`);
    els.progressStats.innerHTML = parts.join('');
  }

  function handleStreamEvent(ev) {
    if (!ev || !ev.type) return;
    if (ev.type === 'cancelled') {
      state.isNativeStreaming = false;
      setBusy(false);
      return;
    }
    if (ev.type === 'start') {
      setBusy(true, `${ev.total_files || 1} dosya akışla okunuyor...`, true);
      if (els.progressBar) els.progressBar.style.width = '2%';
      renderProgressStats({ processed_pages: 0, auto_saved: 0, queued_pages: 0, auto_declined: 0 });
      return;
    }
    if (ev.type === 'progress') {
      const fIdx = ev.file_idx || 1;
      const fTot = ev.total_files || 1;
      const pIdx = ev.page || 0;
      const pTot = ev.total_pages || 0;
      let pct = 5;
      let msg = `${ev.file || 'Dosya'} açılıyor...`;
      if (pTot > 0 && pIdx > 0) {
        const fileFrac = ((fIdx - 1) + (pIdx - 1) / pTot) / fTot;
        pct = Math.min(99, Math.max(3, Math.round(fileFrac * 100)));
        msg = `${ev.file} — Sayfa ${pIdx} / ${pTot} okunuyor... (%${pct})`;
      } else if (fTot > 1) {
        pct = Math.min(95, Math.max(3, Math.round(((fIdx - 1) / fTot) * 100)));
        msg = `Dosya ${fIdx}/${fTot}: ${ev.file || ''} okunuyor...`;
      }
      els.progressText.textContent = msg;
      if (els.progressBar) els.progressBar.style.width = `${pct}%`;
      renderProgressStats(ev);
      return;
    }
    if (ev.type === 'page_ready' && ev.scan) {
      const wasEmpty = state.queue.length === 0 || state.activeIdx < 0;
      state.queue.push({ ...ev.scan, saved: false, edited: false });
      if (wasEmpty) state.activeIdx = state.queue.length - 1;
      renderProgressStats(ev);
      renderAll();
      return;
    }
    if (ev.type === 'error') {
      showToast(`${ev.file || 'Dosya'}: ${ev.error || 'Okuma hatası'}`, 'error');
      return;
    }
    if (ev.type === 'done') {
      state.isNativeStreaming = false;
      state.activeAbort = null;
      if (els.progressBar) els.progressBar.style.width = '100%';
      setBusy(false);

      const parts = [];
      if (ev.processed_pages > 0) parts.push(`${ev.processed_pages} sayfa işlendi`);
      if (ev.auto_saved > 0) parts.push(`${ev.auto_saved} sorunsuz otomatik kaydedildi`);
      if (ev.queued_pages > 0) parts.push(`${ev.queued_pages} inceleme kuyruğunda`);
      if (ev.auto_declined > 0) parts.push(`${ev.auto_declined} rıza reddi otomatik silindi`);
      if (ev.cancelled) parts.unshift('Durduruldu');

      if (parts.length) {
        showToast(parts.join(' · '), ev.cancelled ? 'warn' : 'ok');
      }
      if (ev.auto_saved > 0) {
        onDataChanged();
      }
    }
  }

  if (typeof window !== 'undefined') {
    window.__opiaScanEvent = handleStreamEvent;
  }

  if (els.btnCancelScan) {
    els.btnCancelScan.addEventListener('click', () => {
      els.btnCancelScan.disabled = true;
      els.btnCancelScan.textContent = 'Durduruluyor...';
      if (state.isNativeStreaming && window.AndroidNative?.cancelActiveScan) {
        window.AndroidNative.cancelActiveScan();
      } else if (state.activeAbort) {
        state.activeAbort.abort();
      }
    });
  }

  function setSourceMode(src) {
    state.sourceType = src;
    els.modePhoto.classList.toggle('active', src === 'optik_fotograf');
    els.modeScan.classList.toggle('active', src === 'optik_tarama');
  }

  els.modePhoto.addEventListener('click', () => setSourceMode('optik_fotograf'));
  els.modeScan.addEventListener('click', () => setSourceMode('optik_tarama'));

  els.btnBrowse.addEventListener('click', () => {
    if (typeof window !== 'undefined' && window.AndroidNative?.pickAndScanNative) {
      state.isNativeStreaming = true;
      const autoCommit = Boolean(els.chkAutoCommit?.checked);
      const batch = (els.batchName?.value || '').trim();
      window.AndroidNative.pickAndScanNative(state.sourceType, state.threshold, autoCommit, batch);
      return;
    }
    els.fileInput.click();
  });
  els.btnCamera.addEventListener('click', () => {
    if (typeof window !== 'undefined' && window.AndroidNative?.captureAndScanNative) {
      state.isNativeStreaming = true;
      const autoCommit = Boolean(els.chkAutoCommit?.checked);
      const batch = (els.batchName?.value || '').trim();
      window.AndroidNative.captureAndScanNative(state.sourceType, state.threshold, autoCommit, batch);
      return;
    }
    els.camInput.click();
  });
  els.fileInput.addEventListener('change', (e) => {
    if (e.target.files?.length) handleFiles(Array.from(e.target.files));
    e.target.value = '';
  });
  els.camInput.addEventListener('change', (e) => {
    if (e.target.files?.length) handleFiles(Array.from(e.target.files));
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
    const files = Array.from(e.dataTransfer?.files || []);
    if (files.length) handleFiles(files);
  });

  els.btnDemoFilled.addEventListener('click', () => runDemo('filled'));
  els.btnDemoBlank.addEventListener('click', () => runDemo('blank'));

  async function handleFiles(files) {
    const autoCommit = Boolean(els.chkAutoCommit?.checked);
    const batch = (els.batchName?.value || '').trim();
    const fd = new FormData();
    for (const f of files) fd.append('files', f);
    fd.append('source_type', state.sourceType);
    fd.append('threshold', String(state.threshold));
    fd.append('auto_commit_clean', autoCommit ? 'true' : 'false');
    fd.append('batch_name', batch);

    // Web streaming path via NDJSON (supports 500 MB+ multi-page PDFs with live progress)
    if (!(typeof window !== 'undefined' && window.AndroidNative)) {
      const controller = new AbortController();
      state.activeAbort = controller;
      setBusy(true, `${files.length} dosya sunucuya aktarılıyor...`, true);
      if (els.progressBar) els.progressBar.style.width = '3%';
      let sawDone = false;
      try {
        const res = await fetch('/api/omr/scan-stream', {
          method: 'POST',
          body: fd,
          signal: controller.signal,
        });
        if (!res.ok) {
          let msg = `Tarama başarısız (${res.status})`;
          try {
            const j = await res.json();
            if (j?.detail) msg = j.detail;
          } catch {
            /* ignore */
          }
          throw new Error(msg);
        }
        const reader = res.body?.getReader();
        if (!reader) throw new Error('Akış okuyucu başlatılamadı.');
        const decoder = new TextDecoder('utf-8');
        let buffer = '';
        while (true) {
          const { value, done } = await reader.read();
          if (done) break;
          buffer += decoder.decode(value, { stream: true });
          const lines = buffer.split('\n');
          buffer = lines.pop() || '';
          for (const line of lines) {
            const trimmed = line.trim();
            if (!trimmed) continue;
            try {
              const ev = JSON.parse(trimmed);
              if (ev.type === 'done') sawDone = true;
              handleStreamEvent(ev);
            } catch {
              /* ignore malformed line */
            }
          }
        }
        if (buffer.trim()) {
          try {
            const ev = JSON.parse(buffer.trim());
            if (ev.type === 'done') sawDone = true;
            handleStreamEvent(ev);
          } catch {
            /* ignore */
          }
        }
        if (!sawDone) setBusy(false);
      } catch (err) {
        if (err?.name === 'AbortError') {
          showToast('Tarama kullanıcı tarafından durduruldu.', 'warn');
        } else {
          showToast(err.message || 'Tarama hatası', 'error');
        }
        setBusy(false);
      } finally {
        state.activeAbort = null;
      }
      return;
    }

    // Fallback (only if Android WebView drag-drop is ever triggered)
    setBusy(true, `${files.length} dosya okunuyor ve hizalanıyor...`);
    try {
      const data = await apiFetch('/api/omr/scan', { method: 'POST', body: fd });
      if (data.errors?.length) {
        data.errors.forEach((er) => showToast(`${er.file}: ${er.error}`, 'error'));
      }
      if (data.scans?.length) {
        const startIdx = state.queue.length;
        for (const s of data.scans) {
          state.queue.push({ ...s, saved: false, edited: false });
        }
        state.activeIdx = startIdx;
        renderAll();
        showToast(`${data.scans.length} sayfa başarıyla okundu.`, 'ok');
      }
    } catch (err) {
      showToast(err.message, 'error');
    } finally {
      setBusy(false);
    }
  }

  async function runDemo(mode) {
    setBusy(true, mode === 'blank' ? 'Örnek boş form okunuyor...' : 'Örnek dolu form okunuyor...');
    try {
      const data = await apiFetch(`/api/omr/scan-demo?mode=${mode}&threshold=${state.threshold}`, {
        method: 'POST',
      });
      if (data.scans?.length) {
        state.queue.push({ ...data.scans[0], saved: false, edited: false });
        state.activeIdx = state.queue.length - 1;
        renderAll();
        showToast(mode === 'blank' ? 'Boş form test edildi.' : 'Örnek dolu form başarıyla okundu.', 'ok');
      }
    } catch (err) {
      showToast(err.message, 'error');
    } finally {
      setBusy(false);
    }
  }

  function currentScan() {
    return state.activeIdx >= 0 && state.activeIdx < state.queue.length ? state.queue[state.activeIdx] : null;
  }

  function recomputeSummary(scan) {
    const vals = Object.values(scan.question_status || {});
    const ok = vals.filter((v) => v.status === 'ok').length;
    const low = vals.filter((v) => v.status === 'low_confidence').length;
    const conflict = vals.filter((v) => v.status === 'conflict').length;
    const empty = vals.filter((v) => v.status === 'empty').length;
    const qInfo = analyzeQualityClient(scan.answers, schema);
    const declined = scan.answers?.q1 === DECLINED_CONSENT;
    scan.quality = qInfo;
    scan.summary = {
      total_questions: schema.total_questions,
      ok,
      low_confidence: low,
      conflict,
      empty,
      needs_review: low + conflict > 0 || (scan.alignment?.quality_pct ?? 100) < 40,
      sus_score: computeSusClient(scan.answers, schema),
      pedagogic_mean: computePedagogicMeanClient(scan.answers, schema),
      consent_declined: declined,
      quality_flag: qInfo.flag,
      quality_label: qInfo.label,
      risk_score: qInfo.risk_score,
    };
  }

  function renderQueue() {
    const total = state.queue.length;
    els.batchSection.classList.toggle('hidden', total === 0);
    if (total === 0) return;

    const savedN = state.queue.filter((s) => s.saved).length;
    const declinedN = state.queue.filter((s) => s.answers?.q1 === DECLINED_CONSENT).length;
    const reviewN = state.queue.filter((s) => !s.saved && s.answers?.q1 !== DECLINED_CONSENT && s.summary.needs_review).length;
    els.batchSummary.textContent = `${total} sayfa · ${savedN} kaydedildi · ${reviewN} kontrol bekliyor${declinedN ? ` · ${declinedN} katılmak istemiyor (silinecek)` : ''}`;

    els.queueStrip.innerHTML = state.queue
      .map((s, idx) => {
        const isDecl = s.answers?.q1 === DECLINED_CONSENT;
        const isRand = s.summary?.quality_flag === 'random';
        const cls = isDecl ? 'pill-danger' : s.saved ? 'pill-ok' : isRand ? 'pill-danger' : s.summary.needs_review ? 'pill-warn' : 'pill-accent';
        const txt = isDecl ? 'Reddedildi' : s.saved ? 'Kaydedildi' : isRand ? 'Rastgele!' : s.summary.needs_review ? 'Kontrol' : 'Hazır';
        const sus = isDecl ? 'Oto-Sil' : s.summary.sus_score !== null ? `SUS ${s.summary.sus_score}` : `${s.summary.ok}/27`;
        return `
          <button type="button" class="queue-item ${idx === state.activeIdx ? 'active' : ''}" data-idx="${idx}">
            <div class="queue-item-name" title="${escapeHtml(s.source_file)}">${escapeHtml(s.source_file)}</div>
            <div class="queue-item-meta">
              <span class="pill ${cls}">${txt}</span>
              <span class="mono-xs muted">${sus}</span>
            </div>
          </button>`;
      })
      .join('');

    els.queueStrip.querySelectorAll('.queue-item').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.activeIdx = Number(btn.dataset.idx);
        const cur = currentScan();
        if (cur) {
          state.threshold = cur.threshold ?? schema.default_threshold ?? 0.12;
          els.sliderThreshold.value = String(state.threshold);
          els.thresholdValue.textContent = Number(state.threshold).toFixed(2);
        }
        renderAll();
      });
    });
  }

  function renderOverlay(scan) {
    const cw = scan.canonical_w || 1400;
    const ch = scan.canonical_h || 1980;
    els.svgOverlay.setAttribute('viewBox', `0 0 ${cw} ${ch}`);
    els.svgOverlay.style.display = state.showOverlay ? 'block' : 'none';
    if (!state.showOverlay) return;

    const ns = 'http://www.w3.org/2000/svg';
    els.svgOverlay.innerHTML = '';

    for (const b of scan.boxes || []) {
      const ans = scan.answers[b.question_id];
      const qSt = scan.question_status[b.question_id]?.status || 'empty';
      const isSelected = Array.isArray(ans) ? ans.includes(b.option_value) : ans === b.option_value;

      let stroke = '#8f8b80';
      let fill = 'rgba(143,139,128,0.08)';
      let sw = 2;

      if (isSelected) {
        if (qSt === 'conflict') {
          stroke = '#B42318';
          fill = 'rgba(180,35,24,0.34)';
          sw = 3.5;
        } else if (qSt === 'low_confidence') {
          stroke = '#B4690E';
          fill = 'rgba(180,105,14,0.34)';
          sw = 3.5;
        } else {
          stroke = '#0E7A5F';
          fill = 'rgba(14,122,95,0.30)';
          sw = 3.5;
        }
      } else if (qSt === 'conflict' && b.score >= state.threshold) {
        stroke = '#B42318';
        fill = 'rgba(180,35,24,0.22)';
        sw = 2.5;
      }

      const rect = document.createElementNS(ns, 'rect');
      rect.setAttribute('x', b.x - 2);
      rect.setAttribute('y', b.y - 2);
      rect.setAttribute('width', b.w + 4);
      rect.setAttribute('height', b.h + 4);
      rect.setAttribute('rx', 3);
      rect.setAttribute('fill', fill);
      rect.setAttribute('stroke', stroke);
      rect.setAttribute('stroke-width', sw);
      rect.setAttribute('class', 'omr-box-rect');

      const title = document.createElementNS(ns, 'title');
      title.textContent = `${b.question_id.toUpperCase()} → ${b.option_value} (skor: ${b.score.toFixed(2)})`;
      rect.appendChild(title);

      rect.addEventListener('click', (e) => {
        e.stopPropagation();
        toggleAnswer(scan, b.question_id, b.option_value);
      });
      els.svgOverlay.appendChild(rect);
    }
  }

  function toggleAnswer(scan, qid, value) {
    const q = schema.questions.find((z) => z.id === qid);
    if (!q) return;
    if (q.type === 'multi') {
      const arr = Array.isArray(scan.answers[qid]) ? scan.answers[qid].slice() : [];
      const pos = arr.indexOf(value);
      if (pos >= 0) arr.splice(pos, 1);
      else arr.push(value);
      scan.answers[qid] = arr;
      scan.question_status[qid] = {
        status: arr.length ? 'ok' : 'empty',
        marked_count: arr.length,
        max_score: 1,
      };
    } else {
      scan.answers[qid] = scan.answers[qid] === value ? null : value;
      scan.question_status[qid] = {
        status: scan.answers[qid] !== null ? 'ok' : 'empty',
        marked_count: scan.answers[qid] !== null ? 1 : 0,
        max_score: 1,
      };
    }
    scan.edited = true;
    recomputeSummary(scan);
    renderInspector(scan);
    renderQueue();
  }

  function renderInspector(scan) {
    if (!scan) return;
    els.filename.textContent = scan.source_file;
    const al = scan.alignment || {};
    els.alignMeta.textContent = `Hizalama: ${al.method || '-'} · Kalite: %${al.quality_pct ?? 0}${al.inliers ? ` (${al.inliers} eşleşme)` : ''}`;

    const bust = scan._bust || 0;
    const imgUrl = scan.warped_image_url ? `${scan.warped_image_url}${bust ? `?t=${bust}` : ''}` : '';
    if (els.warpedImg.dataset.src !== imgUrl) {
      els.warpedImg.dataset.src = imgUrl;
      els.warpedImg.src = imgUrl;
    }

    const warns = al.warnings || [];
    els.alignWarnings.classList.toggle('hidden', warns.length === 0);
    els.alignWarnings.textContent = warns.join(' · ');

    els.visualCanvas.style.transform = `scale(${state.zoom})`;
    els.zoomReadout.textContent = `${Math.round(state.zoom * 100)}%`;

    recomputeSummary(scan);
    els.pedMean.textContent = scan.summary.pedagogic_mean !== null ? scan.summary.pedagogic_mean.toFixed(2) : '—';
    els.susScore.textContent = scan.summary.sus_score !== null ? scan.summary.sus_score.toFixed(1) : '—';

    // Consent-declined auto-deletion alert
    const isDeclined = Boolean(scan.summary.consent_declined);
    els.consentAlert.classList.toggle('hidden', !isDeclined);
    if (isDeclined) {
      els.consentAlert.textContent = '⚠ "Hayır, katılmak istemiyorum." işaretlendi — bu form kaydedilmeyecek ve onaylandığında kuyruktan otomatik silinecektir.';
    }

    // Reverse-item careless / random quality alert
    const qi = scan.quality || { flag: 'clean', reasons: [], risk_score: 0 };
    const showQAlert = !isDeclined && (qi.flag === 'random' || qi.flag === 'suspicious');
    els.qualityAlert.classList.toggle('hidden', !showQAlert);
    if (showQAlert) {
      els.qualityAlert.className = `alert-strip ${qi.flag === 'random' ? 'alert-danger' : 'alert-warn'}`;
      els.qualityAlert.textContent = `${qi.flag === 'random' ? 'Rastgele / Tutarsız İşaretleme Tespit Edildi' : 'Şüpheli İşaretleme'} (Risk: ${qi.risk_score}/100): ${(qi.reasons || []).join(' ')}`;
    }

    renderOverlay(scan);

    // Status pills with quick-jump to flagged questions
    const flagged = schema.questions.filter((q) => {
      const st = scan.question_status[q.id]?.status;
      return st === 'conflict' || st === 'low_confidence' || st === 'empty';
    });
    const pillsHtml = [
      `<span class="pill pill-ok">Geçerli: ${scan.summary.ok}</span>`,
      scan.summary.low_confidence ? `<span class="pill pill-warn">Düşük Güven: ${scan.summary.low_confidence}</span>` : '',
      scan.summary.conflict ? `<span class="pill pill-danger">Çakışma: ${scan.summary.conflict}</span>` : '',
      scan.summary.empty ? `<span class="pill pill-neutral">Boş: ${scan.summary.empty}</span>` : '',
    ];
    for (const fq of flagged.slice(0, 8)) {
      const st = scan.question_status[fq.id]?.status;
      const cls = st === 'conflict' ? 'pill-danger' : st === 'low_confidence' ? 'pill-warn' : 'pill-neutral';
      pillsHtml.push(`<button type="button" class="pill ${cls} jump-pill" data-jump="${fq.id}">${fq.id.toUpperCase()} ↗</button>`);
    }
    els.statusPills.innerHTML = pillsHtml.join('');
    els.statusPills.querySelectorAll('[data-jump]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const target = els.questionsHost.querySelector(`[data-qid="${btn.dataset.jump}"]`);
        if (target) target.scrollIntoView({ behavior: 'smooth', block: 'center' });
      });
    });

    // Questions editor grouped by section
    const sections = [
      { id: 1, title: 'Kısım 1 — Onam ve Demografik Bilgiler' },
      { id: 2, title: 'Kısım 2 — Pedagojik ve Arayüz Ölçeği (1–5)' },
      { id: 3, title: 'Kısım 3 — Sistem Kullanılabilirlik Ölçeği / SUS (1–5)' },
    ];
    const parts = [];
    for (const sec of sections) {
      parts.push(`<div class="q-group-title">${sec.title}</div>`);
      for (const q of schema.questions.filter((z) => z.section === sec.id)) {
        const st = scan.question_status[q.id]?.status || 'empty';
        const ans = scan.answers[q.id];
        const badgeCls = st === 'ok' ? 'pill-ok' : st === 'low_confidence' ? 'pill-warn' : st === 'conflict' ? 'pill-danger' : 'pill-neutral';
        const badgeTxt = st === 'ok' ? 'OK' : st === 'low_confidence' ? 'Kontrol' : st === 'conflict' ? 'Çift!' : 'Boş';
        const polTag = q.section === 3 ? (q.polarity === 'negative' ? ' (−)' : ' (+)') : '';
        const dimTag = q.dimension ? ` [${q.dimension}]` : '';

        let chipsHtml = '';
        if (q.type === 'likert') {
          chipsHtml = `<div class="likert-chips">${q.options
            .map((opt) => {
              const sel = Number(ans) === opt;
              return `<button type="button" class="opt-chip ${sel ? 'selected' : ''}" data-qid="${q.id}" data-val="${opt}" data-isnum="1">${opt}</button>`;
            })
            .join('')}</div>`;
        } else {
          chipsHtml = `<div class="opt-chips">${q.options
            .map((opt) => {
              const sel = Array.isArray(ans) ? ans.includes(opt) : ans === opt;
              return `<button type="button" class="opt-chip ${sel ? 'selected' : ''}" data-qid="${q.id}" data-val="${escapeHtml(opt)}">${escapeHtml(opt)}</button>`;
            })
            .join('')}</div>`;
        }

        parts.push(`
          <div class="q-row st-${st}" data-qid="${q.id}">
            <div class="q-row-top">
              <div class="q-row-label"><strong>${q.id.toUpperCase()}${dimTag}${polTag}</strong>${escapeHtml(q.short_label || q.label)}</div>
              <span class="pill ${badgeCls}">${badgeTxt}</span>
            </div>
            ${chipsHtml}
          </div>`);
      }
    }
    els.questionsHost.innerHTML = parts.join('');
    els.questionsHost.querySelectorAll('.opt-chip').forEach((btn) => {
      btn.addEventListener('click', () => {
        const val = btn.dataset.isnum === '1' ? Number(btn.dataset.val) : btn.dataset.val;
        toggleAnswer(scan, btn.dataset.qid, val);
      });
    });

    els.btnSaveCurrent.textContent = scan.saved ? 'Tekrar Kaydet (Kaydedildi)' : 'Bu Formu Onayla ve Kaydet';
    els.btnSaveCurrent.disabled = false;
  }

  function renderAll() {
    renderQueue();
    const cur = currentScan();
    if (cur) renderInspector(cur);
  }

  // Toolbar controls
  els.btnZoomIn.addEventListener('click', () => {
    state.zoom = Math.min(2.2, Math.round((state.zoom + 0.15) * 100) / 100);
    const cur = currentScan();
    if (cur) renderInspector(cur);
  });
  els.btnZoomOut.addEventListener('click', () => {
    state.zoom = Math.max(0.5, Math.round((state.zoom - 0.15) * 100) / 100);
    const cur = currentScan();
    if (cur) renderInspector(cur);
  });
  els.chkOverlay.addEventListener('change', () => {
    state.showOverlay = els.chkOverlay.checked;
    const cur = currentScan();
    if (cur) renderOverlay(cur);
  });

  // Live instant client-side re-thresholding!
  els.sliderThreshold.addEventListener('input', () => {
    const val = Number(els.sliderThreshold.value);
    state.threshold = val;
    els.thresholdValue.textContent = val.toFixed(2);
    const cur = currentScan();
    if (!cur) return;
    cur.threshold = val;
    const { answers, statusMap } = classifyBoxesClient(cur.boxes, schema, val);
    cur.answers = answers;
    cur.question_status = statusMap;
    renderInspector(cur);
    renderQueue();
  });

  els.btnRotate90.addEventListener('click', async () => {
    const cur = currentScan();
    if (!cur) return;
    const nextRot = ((cur.rotation_deg || 0) + 90) % 360;
    setBusy(true, `Form ${nextRot}° döndürülüyor ve yeniden okunuyor...`);
    try {
      const updated = await apiFetch(`/api/omr/rescan/${cur.scan_id}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ rotation_deg: nextRot, threshold: state.threshold }),
      });
      state.queue[state.activeIdx] = { ...updated, saved: cur.saved, edited: false, _bust: Date.now() };
      renderAll();
      showToast('Form yeniden hizalandı ve okundu.', 'ok');
    } catch (err) {
      showToast(err.message, 'error');
    } finally {
      setBusy(false);
    }
  });

  // Manual 4-corner alignment modal
  els.btnManualCorners.addEventListener('click', () => {
    const cur = currentScan();
    if (!cur || !cur.orig_image_url) {
      showToast('Orijinal görsel bulunamadı.', 'warn');
      return;
    }
    const [ow, oh] = cur.orig_image_size || [1000, 1400];
    const det = cur.alignment?.detected_corners;
    state.manualCorners =
      Array.isArray(det) && det.length === 4
        ? det.map((p) => [p[0], p[1]])
        : [
            [ow * 0.1, oh * 0.22],
            [ow * 0.9, oh * 0.22],
            [ow * 0.9, oh * 0.9],
            [ow * 0.1, oh * 0.9],
          ];
    els.cornersImg.src = `${cur.orig_image_url}?t=${Date.now()}`;
    els.cornersSvg.setAttribute('viewBox', `0 0 ${ow} ${oh}`);
    els.cornersModal.classList.remove('hidden');
    drawCornersOverlay();
  });

  function drawCornersOverlay() {
    const ns = 'http://www.w3.org/2000/svg';
    els.cornersSvg.innerHTML = '';
    if (state.manualCorners.length === 4) {
      const poly = document.createElementNS(ns, 'polygon');
      poly.setAttribute('points', state.manualCorners.map((p) => `${p[0]},${p[1]}`).join(' '));
      poly.setAttribute('fill', 'rgba(15,107,117,0.16)');
      poly.setAttribute('stroke', '#0F6B75');
      poly.setAttribute('stroke-width', '3');
      els.cornersSvg.appendChild(poly);
    }
    const labels = ['1. T1 Üst-Sol', '2. T1 Üst-Sağ', '3. T3 Alt-Sağ', '4. T3 Alt-Sol'];
    state.manualCorners.forEach((p, idx) => {
      const g = document.createElementNS(ns, 'g');
      const c = document.createElementNS(ns, 'circle');
      c.setAttribute('cx', p[0]);
      c.setAttribute('cy', p[1]);
      c.setAttribute('r', '14');
      c.setAttribute('fill', '#0F6B75');
      c.setAttribute('stroke', '#FFFFFF');
      c.setAttribute('stroke-width', '3');
      c.style.cursor = 'grab';
      c.addEventListener('pointerdown', (e) => {
        e.stopPropagation();
        state.dragIdx = idx;
      });
      const t = document.createElementNS(ns, 'text');
      t.setAttribute('x', p[0]);
      t.setAttribute('y', p[1] + 5);
      t.setAttribute('text-anchor', 'middle');
      t.setAttribute('fill', '#FFFFFF');
      t.setAttribute('font-size', '14');
      t.setAttribute('font-weight', '700');
      t.style.pointerEvents = 'none';
      t.textContent = String(idx + 1);
      const title = document.createElementNS(ns, 'title');
      title.textContent = labels[idx];
      g.appendChild(title);
      g.appendChild(c);
      g.appendChild(t);
      els.cornersSvg.appendChild(g);
    });
  }

  function svgCoords(ev) {
    const rect = els.cornersSvg.getBoundingClientRect();
    const vb = els.cornersSvg.viewBox.baseVal;
    return [
      ((ev.clientX - rect.left) / rect.width) * vb.width,
      ((ev.clientY - rect.top) / rect.height) * vb.height,
    ];
  }

  els.cornersSvg.addEventListener('pointermove', (e) => {
    if (state.dragIdx < 0) return;
    state.manualCorners[state.dragIdx] = svgCoords(e);
    drawCornersOverlay();
  });
  window.addEventListener('pointerup', () => { state.dragIdx = -1; });
  els.cornersSvg.addEventListener('click', (e) => {
    if (state.manualCorners.length >= 4) return;
    state.manualCorners.push(svgCoords(e));
    drawCornersOverlay();
  });
  els.btnCornersReset.addEventListener('click', () => {
    state.manualCorners = [];
    drawCornersOverlay();
  });
  els.btnCornersApply.addEventListener('click', async () => {
    const cur = currentScan();
    if (!cur || state.manualCorners.length !== 4) {
      showToast('Lütfen 4 köşe noktasının tamamını seçin.', 'warn');
      return;
    }
    els.cornersModal.classList.add('hidden');
    setBusy(true, 'Seçilen 4 köşeye göre form yeniden hizalanıyor...');
    try {
      const updated = await apiFetch(`/api/omr/rescan/${cur.scan_id}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          rotation_deg: 0,
          threshold: state.threshold,
          manual_corners: state.manualCorners,
        }),
      });
      state.queue[state.activeIdx] = { ...updated, saved: cur.saved, edited: false, _bust: Date.now() };
      renderAll();
      showToast('Manuel hizalama uygulandı.', 'ok');
    } catch (err) {
      showToast(err.message, 'error');
    } finally {
      setBusy(false);
    }
  });

  // Save actions
  els.btnSaveCurrent.addEventListener('click', async () => {
    const cur = currentScan();
    if (!cur) return;
    if (cur.answers?.q1 === DECLINED_CONSENT) {
      state.queue.splice(state.activeIdx, 1);
      state.activeIdx = Math.min(state.activeIdx, state.queue.length - 1);
      renderAll();
      showToast('Katılmak istemiyorum işaretli form otomatik silindi.', 'warn');
      return;
    }
    els.btnSaveCurrent.disabled = true;
    try {
      const res = await apiFetch('/api/omr/commit', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          items: [
            {
              scan_id: cur.scan_id,
              source_type: cur.source_type,
              source_file: cur.source_file,
              batch_name: els.batchName.value.trim() || 'Optik Tarama',
              answers: cur.answers,
            },
          ],
        }),
      });
      if (res.rejected_declined_count > 0) {
        state.queue.splice(state.activeIdx, 1);
        state.activeIdx = Math.min(state.activeIdx, state.queue.length - 1);
        renderAll();
        showToast('Katılmak istemiyorum işaretli form otomatik silindi.', 'warn');
      } else {
        cur.saved = true;
        renderAll();
        onDataChanged();
        showToast('Form istatistiklere kaydedildi.', 'ok');
      }
    } catch (err) {
      showToast(err.message, 'error');
      els.btnSaveCurrent.disabled = false;
    }
  });

  els.btnSaveAllClean.addEventListener('click', async () => {
    // Auto-purge any declined-consent forms sitting in queue first
    const declinedBefore = state.queue.filter((s) => s.answers?.q1 === DECLINED_CONSENT).length;
    if (declinedBefore > 0) {
      state.queue = state.queue.filter((s) => s.answers?.q1 !== DECLINED_CONSENT);
      state.activeIdx = state.queue.length ? Math.min(state.activeIdx, state.queue.length - 1) : -1;
    }
    const clean = state.queue.filter((s) => !s.saved && !s.summary.needs_review);
    if (!clean.length) {
      renderAll();
      showToast(
        declinedBefore ? `${declinedBefore} katılmak istemeyen form silindi; kaydedilecek sorunsuz form kalmadı.` : 'Kaydedilmemiş sorunsuz form bulunamadı.',
        'warn'
      );
      return;
    }
    try {
      const payload = clean.map((s) => ({
        scan_id: s.scan_id,
        source_type: s.source_type,
        source_file: s.source_file,
        batch_name: els.batchName.value.trim() || 'Optik Tarama',
        answers: s.answers,
      }));
      const res = await apiFetch('/api/omr/commit', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ items: payload }),
      });
      clean.forEach((s) => { s.saved = true; });
      renderAll();
      onDataChanged();
      const rejTotal = declinedBefore + (res.rejected_declined_count || 0);
      showToast(
        `${res.inserted_count} form kaydedildi${rejTotal ? ` (${rejTotal} katılmak istemeyen otomatik silindi)` : ''}.`,
        'ok'
      );
    } catch (err) {
      showToast(err.message, 'error');
    }
  });

  els.btnClearQueue.addEventListener('click', () => {
    state.queue = [];
    state.activeIdx = -1;
    renderQueue();
  });
}
