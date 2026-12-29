/** İstatistikler & Analiz workspace with inline SVG charts, Likert stacked bars, SUS gauge & histogram, and cross-tabs. */

import { apiFetch, escapeHtml, showToast, triggerDownload } from './api.js';

const LIKERT_COLORS = {
  1: '#C24141',
  2: '#DE8A5A',
  3: '#C9C3B4',
  4: '#5BA4A6',
  5: '#0F6B75',
};

export function initStats(schema) {
  const els = {
    fltSource: document.getElementById('flt-source'),
    fltConsent: document.getElementById('flt-consent'),
    fltQ2: document.getElementById('flt-q2'),
    fltQ3: document.getElementById('flt-q3'),
    fltQ4: document.getElementById('flt-q4'),
    btnReset: document.getElementById('btn-reset-filters'),
    btnXlsx: document.getElementById('btn-export-xlsx'),
    btnCsv: document.getElementById('btn-export-csv'),
    btnJson: document.getElementById('btn-export-json'),
    emptyState: document.getElementById('stats-empty-state'),
    content: document.getElementById('stats-content'),
    kpiGrid: document.getElementById('stats-kpi-grid'),
    demographicsGrid: document.getElementById('stats-demographics-grid'),
    dimensionsChart: document.getElementById('stats-dimensions-chart'),
    pedLegend: document.getElementById('stats-ped-likert-legend'),
    pedBars: document.getElementById('stats-ped-bars'),
    pedTable: document.getElementById('stats-ped-table'),
    susGauge: document.getElementById('stats-sus-gauge'),
    susHist: document.getElementById('stats-sus-histogram'),
    susTable: document.getElementById('stats-sus-table'),
    crosstabsGrid: document.getElementById('stats-crosstabs-grid'),
  };

  // Populate filter dropdowns from schema
  const fillSelect = (sel, qid) => {
    const q = schema.questions.find((z) => z.id === qid);
    if (!q) return;
    sel.innerHTML = `<option value="">Tümü</option>` + q.options.map((o) => `<option value="${escapeHtml(o)}">${escapeHtml(o)}</option>`).join('');
  };
  fillSelect(els.fltQ2, 'q2');
  fillSelect(els.fltQ3, 'q3');
  fillSelect(els.fltQ4, 'q4');

  // Likert legend
  els.pedLegend.innerHTML = [1, 2, 3, 4, 5]
    .map((k) => `<span><i class="swatch" style="background:${LIKERT_COLORS[k]}"></i>${k}: ${escapeHtml(schema.likert_labels[k])}</span>`)
    .join('');

  function queryString() {
    const p = new URLSearchParams();
    p.set('source', els.fltSource.value);
    p.set('consent', els.fltConsent.value);
    if (els.fltQ2.value) p.set('q2', els.fltQ2.value);
    if (els.fltQ3.value) p.set('q3', els.fltQ3.value);
    if (els.fltQ4.value) p.set('q4', els.fltQ4.value);
    return p.toString();
  }

  [els.fltSource, els.fltConsent, els.fltQ2, els.fltQ3, els.fltQ4].forEach((s) => {
    s.addEventListener('change', () => refresh());
  });
  els.btnReset.addEventListener('click', () => {
    els.fltSource.value = 'all';
    els.fltConsent.value = 'approved_only';
    els.fltQ2.value = '';
    els.fltQ3.value = '';
    els.fltQ4.value = '';
    refresh();
  });

  els.btnXlsx.addEventListener('click', () => { triggerDownload(`/api/export/xlsx?${queryString()}`, 'opia_anket_istatistikleri.xlsx'); });
  els.btnCsv.addEventListener('click', () => { triggerDownload(`/api/export/csv?${queryString()}`, 'opia_anket_yanitlari.csv'); });
  els.btnJson.addEventListener('click', () => { triggerDownload(`/api/export/json?${queryString()}`, 'opia_anket_verileri.json'); });

  async function refresh() {
    try {
      const data = await apiFetch(`/api/stats?${queryString()}`);
      renderStats(data);
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  function renderStats(data) {
    const ov = data.overview;
    if (!ov.total_responses) {
      els.emptyState.classList.remove('hidden');
      els.content.classList.add('hidden');
      return;
    }
    els.emptyState.classList.add('hidden');
    els.content.classList.remove('hidden');

    // KPI Cards
    const fmt = (v, suffix = '') => (v === null || v === undefined ? '—' : `${v}${suffix}`);
    els.kpiGrid.innerHTML = `
      <div class="kpi-card">
        <div class="kpi-label">Toplam Yanıt (N)</div>
        <div class="kpi-value">${ov.total_responses}</div>
        <div class="kpi-sub">Optik: ${ov.optik_total} · Forms: ${ov.source_counts.google_forms}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">Katılım Onamı</div>
        <div class="kpi-value">${ov.consent_pct}%</div>
        <div class="kpi-sub">${ov.consent_yes} onaylayan · ${ov.consent_no} reddeden</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">Kısım 2 Pedagojik Ort.</div>
        <div class="kpi-value accent">${fmt(ov.pedagogic.mean, ' / 5')}</div>
        <div class="kpi-sub">SS: ${fmt(ov.pedagogic.sd)} · Medyan: ${fmt(ov.pedagogic.median)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">SUS Kullanılabilirlik</div>
        <div class="kpi-value accent">${fmt(ov.sus.mean)}</div>
        <div class="kpi-sub">Not: <strong>${escapeHtml(ov.sus.grade)}</strong> · ${escapeHtml(ov.sus.adjective)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">Cronbach Alfa (α)</div>
        <div class="kpi-value" style="font-size:21px;padding-top:6px;">
          P: ${fmt(ov.pedagogic.cronbach_alpha)} <span class="muted" style="font-size:15px;">|</span> S: ${fmt(ov.sus.cronbach_alpha)}
        </div>
        <div class="kpi-sub">Kısım 2 (12) · SUS (10, ters kodlu)</div>
      </div>`;

    // Demographics
    els.demographicsGrid.innerHTML = data.demographics
      .map((blk) => {
        const extra = blk.type === 'multi'
          ? `<span class="muted small"> · Çoklu seçim (ort. ${blk.avg_selections ?? 0} araç/öğrenci)</span>`
          : '';
        const rows = blk.items
          .map((it) => `
            <div class="bar-row">
              <div class="bar-label" title="${escapeHtml(it.option)}">${escapeHtml(it.option)}</div>
              <div class="bar-track"><div class="bar-fill" style="width:${Math.min(100, it.pct)}%;"></div></div>
              <div class="bar-stat">${it.count} (${it.pct}%)</div>
            </div>`)
          .join('');
        return `
          <div class="card section-card" style="margin-bottom:0;">
            <h4 class="sub-heading">${escapeHtml(blk.number)}. ${escapeHtml(blk.short_label)}${extra}</h4>
            ${rows}
          </div>`;
      })
      .join('');

    // Kısım 2 Dimensions
    els.dimensionsChart.innerHTML = data.pedagogic.dimensions
      .map((d) => {
        const w = d.mean !== null ? (d.mean / 5) * 100 : 0;
        return `
          <div class="bar-row" style="grid-template-columns: minmax(180px, 290px) 1fr 110px;">
            <div class="bar-label" title="${escapeHtml(d.title)}"><strong>${d.code}.</strong> ${escapeHtml(d.short_title)}</div>
            <div class="bar-track" style="height:18px;"><div class="bar-fill" style="width:${w}%;"></div></div>
            <div class="bar-stat">${d.mean !== null ? `${d.mean.toFixed(2)} ± ${d.sd?.toFixed(2) ?? '0.00'}` : '—'}</div>
          </div>`;
      })
      .join('');

    // Kısım 2 Stacked Likert Bars
    els.pedBars.innerHTML = data.pedagogic.items
      .map((it) => {
        const segs = [1, 2, 3, 4, 5]
          .map((k) => {
            const p = it.percentages[k];
            if (!p) return '';
            return `<div class="stacked-seg" style="width:${p}%;background:${LIKERT_COLORS[k]};" title="${k} (${schema.likert_labels[k]}): ${it.counts[k]} (%${p})"></div>`;
          })
          .join('');
        return `
          <div class="stacked-row">
            <div class="mono-xs"><strong>${it.id.toUpperCase()}</strong></div>
            <div class="bar-label muted" title="${escapeHtml(it.label)}">${escapeHtml(it.label)}</div>
            <div class="stacked-track">${segs}</div>
            <div class="stacked-mean">${it.mean !== null ? `x̄ ${it.mean.toFixed(2)}` : '—'}</div>
          </div>`;
      })
      .join('');

    els.pedTable.innerHTML = data.pedagogic.items
      .map((it) => `
        <tr>
          <td class="mono-xs"><strong>${it.id.toUpperCase()}</strong></td>
          <td><span class="pill pill-accent">${it.dimension}</span></td>
          <td style="max-width:440px;">${escapeHtml(it.label)}</td>
          <td class="mono-xs">${it.n}</td>
          <td class="mono-xs"><strong>${it.mean !== null ? it.mean.toFixed(2) : '—'}</strong></td>
          <td class="mono-xs">${it.sd !== null ? it.sd.toFixed(2) : '—'}</td>
          <td class="mono-xs">${it.median !== null ? it.median.toFixed(1) : '—'}</td>
          <td class="mono-xs">${it.agree_pct}%</td>
        </tr>`)
      .join('');

    // SUS Benchmark Gauge (inline SVG)
    const sMean = ov.sus.mean;
    const markerX = sMean !== null ? 20 + (Math.max(0, Math.min(100, sMean)) / 100) * 460 : 20;
    els.susGauge.innerHTML = `
      <svg viewBox="0 0 500 130" width="100%" aria-label="SUS Benchmark Ölçeği">
        <rect x="20" y="38" width="230" height="26" rx="4" fill="#FEECEB" stroke="#EAB8B4" />
        <rect x="250" y="38" width="62" height="26" fill="#FDF2DF" stroke="#EBD2A0" />
        <rect x="312" y="38" width="168" height="26" rx="4" fill="#E3F5EF" stroke="#A6DAC8" />
        <text x="135" y="55" text-anchor="middle" font-size="11" fill="#B42318" font-weight="600">Zayıf / Kabul Edilemez</text>
        <text x="281" y="55" text-anchor="middle" font-size="10.5" fill="#B4690E" font-weight="600">Sınırda</text>
        <text x="396" y="55" text-anchor="middle" font-size="11" fill="#0E7A5F" font-weight="600">Kabul Edilebilir (İyi–Mükemmel)</text>
        <line x1="333" y1="32" x2="333" y2="74" stroke="#5A626A" stroke-dasharray="3 2" stroke-width="1.5" />
        <text x="333" y="88" text-anchor="middle" font-size="10" fill="#5A626A">Ort. Referans (68)</text>
        ${sMean !== null ? `
          <line x1="${markerX}" y1="22" x2="${markerX}" y2="72" stroke="#0F6B75" stroke-width="3.5" stroke-linecap="round" />
          <circle cx="${markerX}" cy="22" r="5" fill="#0F6B75" />
          <text x="${markerX}" y="13" text-anchor="middle" font-size="12" font-weight="700" fill="#0F6B75" font-family="JetBrains Mono, monospace">${sMean.toFixed(1)}</text>
        ` : ''}
        <text x="20" y="114" font-size="10" fill="#7C848D">0</text>
        <text x="135" y="114" text-anchor="middle" font-size="10" fill="#7C848D">25</text>
        <text x="250" y="114" text-anchor="middle" font-size="10" fill="#7C848D">50</text>
        <text x="365" y="114" text-anchor="middle" font-size="10" fill="#7C848D">75</text>
        <text x="480" y="114" text-anchor="end" font-size="10" fill="#7C848D">100</text>
      </svg>
      <div class="small muted" style="text-align:center;">
        Geçerli SUS formu: <strong>${ov.sus.valid_n}</strong> · Min: <strong>${ov.sus.min ?? '—'}</strong> · Maks: <strong>${ov.sus.max ?? '—'}</strong> · Derece: <strong>${escapeHtml(ov.sus.grade)} (${escapeHtml(ov.sus.adjective)})</strong>
      </div>`;

    // SUS Histogram (inline SVG)
    const bins = data.sus.histogram;
    const maxBin = Math.max(1, ...bins.map((b) => b.count));
    const barsSvg = bins
      .map((b, i) => {
        const bw = 38;
        const gap = 7;
        const x = 28 + i * (bw + gap);
        const h = (b.count / maxBin) * 86;
        const y = 104 - h;
        const col = b.start >= 68 ? '#0F6B75' : b.start >= 50 ? '#DE8A5A' : '#C24141';
        return `
          <rect x="${x}" y="${y}" width="${bw}" height="${Math.max(h, b.count ? 2 : 0)}" rx="3" fill="${col}">
            <title>${b.range}: ${b.count} öğrenci</title>
          </rect>
          ${b.count ? `<text x="${x + bw / 2}" y="${y - 4}" text-anchor="middle" font-size="10" fill="#181C20" font-family="JetBrains Mono, monospace">${b.count}</text>` : ''}
          <text x="${x + bw / 2}" y="120" text-anchor="middle" font-size="9.5" fill="#5A626A">${b.start}</text>`;
      })
      .join('');
    els.susHist.innerHTML = `<svg viewBox="0 0 490 132" width="100%" aria-label="SUS Histogram"><line x1="22" y1="104" x2="480" y2="104" stroke="#DFDCD2" />${barsSvg}</svg>`;

    // SUS items table
    els.susTable.innerHTML = data.sus.items
      .map((it) => `
        <tr>
          <td class="mono-xs"><strong>${it.id.toUpperCase()}</strong></td>
          <td><span class="pill ${it.polarity === 'positive' ? 'pill-ok' : 'pill-warn'}">${it.polarity === 'positive' ? 'Olumlu +' : 'Ters −'}</span></td>
          <td style="max-width:390px;">${escapeHtml(it.label)}</td>
          ${[1, 2, 3, 4, 5].map((k) => `<td class="mono-xs">${it.counts[k]}</td>`).join('')}
          <td class="mono-xs"><strong>${it.mean !== null ? it.mean.toFixed(2) : '—'}</strong></td>
          <td class="mono-xs">${it.sd !== null ? it.sd.toFixed(2) : '—'}</td>
        </tr>`)
      .join('');

    // Cross-tabs
    const ctDefs = [
      { key: 'institution', title: 'Kurum Türüne Göre' },
      { key: 'grade', title: 'Sınıf Düzeyine Göre' },
      { key: 'module', title: 'Tercih Edilen Ders Modülüne Göre' },
      { key: 'source', title: 'Veri Kaynağına Göre (Optik vs Google Forms)' },
    ];
    els.crosstabsGrid.innerHTML = ctDefs
      .map((ct) => {
        const rows = (data.crosstabs[ct.key] || [])
          .map((r) => `
            <tr>
              <td>${escapeHtml(r.group)}</td>
              <td class="mono-xs">${r.n}</td>
              <td class="mono-xs">${r.pedagogic_mean !== null ? r.pedagogic_mean.toFixed(2) : '—'}</td>
              <td class="mono-xs"><strong>${r.sus_mean !== null ? r.sus_mean.toFixed(1) : '—'}</strong></td>
              <td><span class="pill pill-accent">${escapeHtml(r.sus_grade)}</span></td>
            </tr>`)
          .join('');
        return `
          <div class="card section-card" style="margin-bottom:0;">
            <h4 class="sub-heading">${ct.title}</h4>
            <div class="table-wrap">
              <table class="data-table data-table-compact">
                <thead><tr><th>Grup</th><th>n</th><th>Kısım 2</th><th>SUS</th><th>Not</th></tr></thead>
                <tbody>${rows || '<tr><td colspan="5" class="muted">Veri yok</td></tr>'}</tbody>
              </table>
            </div>
          </div>`;
      })
      .join('');
  }

  return { refresh };
}
