/** İstatistikler & Bilimsel Grafik Stüdyosu:
 *  - Reverse-item & careless/random-response quality dashboard (with 1-click delete & alpha before/after)
 *  - Publication-ready SVG charts (Radar, Box Plot, Diverging Stacked Likert, SUS Gauge & Histogram,
 *    Spearman ρ Correlation Heatmap, Pedagogic vs SUS Scatter + OLS Regression) with 1-click PNG export
 *  - Inferential hypothesis test summaries (One-sample t-test, Kruskal-Wallis H, Mann-Whitney U, 95% CI, skewness/kurtosis)
 */

import { apiFetch, escapeHtml, exportSvgAsPng, showToast, sourceLabel, triggerDownload } from './api.js';

const LIKERT_COLORS = {
  1: '#C24141',
  2: '#DE8A5A',
  3: '#C9C3B4',
  4: '#5BA4A6',
  5: '#0F6B75',
};

export function initStats(schema, onDataChanged = () => {}) {
  const els = {
    fltSource: document.getElementById('flt-source'),
    fltQuality: document.getElementById('flt-quality'),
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
    qualityCard: document.getElementById('stats-quality-card'),
    demographicsGrid: document.getElementById('stats-demographics-grid'),
    radarChart: document.getElementById('stats-radar-chart'),
    boxPlotChart: document.getElementById('stats-boxplot-chart'),
    pedLegend: document.getElementById('stats-ped-likert-legend'),
    divergingPed: document.getElementById('stats-diverging-ped'),
    pedTable: document.getElementById('stats-ped-table'),
    susGauge: document.getElementById('stats-sus-gauge'),
    susHist: document.getElementById('stats-sus-histogram'),
    divergingSus: document.getElementById('stats-diverging-sus'),
    susTable: document.getElementById('stats-sus-table'),
    corrHeatmap: document.getElementById('stats-corr-heatmap'),
    scatterChart: document.getElementById('stats-scatter-chart'),
    inferentialTables: document.getElementById('stats-inferential-tables'),
    crosstabsGrid: document.getElementById('stats-crosstabs-grid'),
  };

  const fillSelect = (sel, qid) => {
    const q = schema.questions.find((z) => z.id === qid);
    if (!q) return;
    sel.innerHTML = `<option value="">Tümü</option>` + q.options.map((o) => `<option value="${escapeHtml(o)}">${escapeHtml(o)}</option>`).join('');
  };
  fillSelect(els.fltQ2, 'q2');
  fillSelect(els.fltQ3, 'q3');
  fillSelect(els.fltQ4, 'q4');

  els.pedLegend.innerHTML = [1, 2, 3, 4, 5]
    .map((k) => `<span><i class="swatch" style="background:${LIKERT_COLORS[k]}"></i>${k}: ${escapeHtml(schema.likert_labels[k])}</span>`)
    .join('');

  // Wire all "PNG İndir" buttons
  document.querySelectorAll('.btn-dl-chart').forEach((btn) => {
    btn.addEventListener('click', () => {
      const container = document.getElementById(btn.dataset.target);
      const svg = container?.querySelector('svg');
      if (!svg) {
        showToast('İndirilecek grafik bulunamadı.', 'warn');
        return;
      }
      exportSvgAsPng(svg, btn.dataset.file || 'opia_grafik.png');
    });
  });

  function queryString() {
    const p = new URLSearchParams();
    p.set('source', els.fltSource.value);
    p.set('quality', els.fltQuality.value);
    p.set('consent', els.fltConsent.value);
    if (els.fltQ2.value) p.set('q2', els.fltQ2.value);
    if (els.fltQ3.value) p.set('q3', els.fltQ3.value);
    if (els.fltQ4.value) p.set('q4', els.fltQ4.value);
    return p.toString();
  }

  [els.fltSource, els.fltQuality, els.fltConsent, els.fltQ2, els.fltQ3, els.fltQ4].forEach((s) => {
    s.addEventListener('change', () => refresh());
  });
  els.btnReset.addEventListener('click', () => {
    els.fltSource.value = 'all';
    els.fltQuality.value = 'exclude_random';
    els.fltConsent.value = 'all';
    els.fltQ2.value = '';
    els.fltQ3.value = '';
    els.fltQ4.value = '';
    refresh();
  });

  els.btnXlsx.addEventListener('click', () => triggerDownload(`/api/export/xlsx?${queryString()}`, 'opia_anket_istatistikleri.xlsx'));
  els.btnCsv.addEventListener('click', () => triggerDownload(`/api/export/csv?${queryString()}`, 'opia_anket_yanitlari.csv'));
  els.btnJson.addEventListener('click', () => triggerDownload(`/api/export/json?${queryString()}`, 'opia_anket_verileri.json'));

  async function refresh() {
    try {
      const data = await apiFetch(`/api/stats?${queryString()}`);
      renderStats(data);
    } catch (err) {
      showToast(err.message, 'error');
    }
  }

  function fmt(v, digits = 2, suffix = '') {
    if (v === null || v === undefined || Number.isNaN(Number(v))) return '—';
    return `${Number(v).toFixed(digits)}${suffix}`;
  }

  function fmtP(p) {
    if (p === null || p === undefined) return '—';
    if (p < 0.001) return '< 0.001 ***';
    if (p < 0.01) return `${p.toFixed(3)} **`;
    if (p < 0.05) return `${p.toFixed(3)} *`;
    return p.toFixed(3);
  }

  function renderQualityPanel(dq) {
    const c = dq.counts || { clean: 0, suspicious: 0, random: 0 };
    const ac = dq.alpha_comparison || {};
    const revHtml = (dq.reverse_items || [])
      .map(
        (rm) => `
        <div class="reverse-item-chip">
          <div class="rev-head">
            <span class="mono-xs">${escapeHtml(rm.short_label)}</span>
            <span class="mono-xs muted">Ham: <strong>${rm.raw_mean !== null ? rm.raw_mean.toFixed(2) : '—'}</strong> → Ters: <strong>${rm.reversed_mean !== null ? rm.reversed_mean.toFixed(2) : '—'}</strong></span>
          </div>
          <div class="rev-desc">${escapeHtml(rm.label)}</div>
        </div>`
      )
      .join('');

    const flagged = dq.flagged_responses || [];
    const flaggedRowsHtml = flagged
      .map((fr) => {
        const cls = fr.flag === 'random' ? 'pill-danger' : 'pill-warn';
        return `
          <tr>
            <td>
              <div style="font-weight:500;">${escapeHtml(fr.source_file)}</div>
              <div class="muted small">${escapeHtml(sourceLabel(fr.source))}</div>
            </td>
            <td><span class="pill ${cls}">${escapeHtml(fr.label)}</span></td>
            <td class="mono-xs"><strong>${fr.risk_score}/100</strong></td>
            <td class="mono-xs">${fr.pn_discrepancy !== null ? fr.pn_discrepancy.toFixed(2) : '—'}</td>
            <td class="mono-xs">${fr.pedagogic_mean !== null ? fr.pedagogic_mean.toFixed(2) : '—'} / ${fr.sus_score !== null ? fr.sus_score.toFixed(1) : '—'}</td>
            <td class="small">${fr.reasons.map((r) => `<div>• ${escapeHtml(r)}</div>`).join('')}</td>
            <td style="text-align:right;">
              <button type="button" class="btn btn-danger btn-xs btn-del-one-flagged" data-id="${fr.id}">Sil</button>
            </td>
          </tr>`;
      })
      .join('');

    els.qualityCard.innerHTML = `
      <div class="quality-top-bar">
        <div class="quality-metrics">
          <div class="q-stat-box st-ok"><div class="q-stat-lbl">Tutarlı</div><div class="q-stat-val">${c.clean}</div></div>
          <div class="q-stat-box st-warn"><div class="q-stat-lbl">Şüpheli</div><div class="q-stat-val">${c.suspicious}</div></div>
          <div class="q-stat-box st-danger"><div class="q-stat-lbl">Rastgele</div><div class="q-stat-val">${c.random}</div></div>
          <div class="q-stat-box">
            <div class="q-stat-lbl">SUS α (Ham → Temiz)</div>
            <div class="q-stat-val" style="font-size:15px;">${ac.sus_raw ?? '—'} → ${ac.sus_active ?? '—'}</div>
          </div>
          <div class="q-stat-box">
            <div class="q-stat-lbl">Pedagojik α (Ham → Temiz)</div>
            <div class="q-stat-val" style="font-size:15px;">${ac.ped_raw ?? '—'} → ${ac.ped_active ?? '—'}</div>
          </div>
        </div>
        <div style="display:flex;gap:8px;flex-wrap:wrap;">
          ${c.random > 0 ? `<button id="btn-purge-random" type="button" class="btn btn-danger btn-sm">Rastgele İşaretlenenleri Sil (${c.random})</button>` : ''}
          ${c.random + c.suspicious > 0 ? `<button id="btn-purge-all-flagged" type="button" class="btn btn-secondary btn-sm">Tüm Şüpheli + Rastgeleleri Sil (${c.random + c.suspicious})</button>` : ''}
        </div>
      </div>

      <div class="small muted mb-sm">
        <strong>Tespit Edilen Ters Maddeler (5 Adet):</strong> Kısım 2'deki 12 maddenin tamamı <em>olumlu</em> yönlüdür. Kısım 3 (SUS) ölçeğindeki çift numaralı 5 madde (<strong>S2, S4, S6, S8, S10</strong>) <em>olumsuz / ters kodlu</em> maddelerdir. Olumlu ve ters maddelere aynı anda yüksek (veya düşük) puan veren katılımcılar psikometrik çelişki (<code>D_PN</code>, düz çizgi, zıt madde çiftleri ve ölçekler arası tutarsızlık) ölçütleriyle otomatik yakalanır.
      </div>
      <div class="reverse-list">${revHtml}</div>

      ${
        flagged.length > 0
          ? `<h4 class="sub-heading mt-md">Rastgele veya Tutarsız İşaretlendiği Tespit Edilen Formlar (${flagged.length})</h4>
             <div class="table-wrap">
               <table class="data-table data-table-compact">
                 <thead>
                   <tr>
                     <th>Form</th>
                     <th>Durum</th>
                     <th>Risk</th>
                     <th>D_PN Farkı</th>
                     <th>Kısım 2 / SUS</th>
                     <th>Tespit Gerekçesi</th>
                     <th style="text-align:right;">İşlem</th>
                   </tr>
                 </thead>
                 <tbody>${flaggedRowsHtml}</tbody>
               </table>
             </div>`
          : `<div class="alert-strip alert-ok" style="border-radius:6px;border:1px solid #b5dfd3;">Tüm kayıtlar ters madde tutarlılık denetiminden geçti — rastgele veya çelişkili yanıt tespit edilmedi.</div>`
      }
    `;

    els.qualityCard.querySelector('#btn-purge-random')?.addEventListener('click', async () => {
      try {
        const res = await apiFetch('/api/responses/delete-flagged?mode=random', { method: 'POST' });
        showToast(`${res.deleted_count} rastgele yanıt kalıcı olarak silindi.`, 'ok');
        onDataChanged();
        refresh();
      } catch (err) {
        showToast(err.message, 'error');
      }
    });
    els.qualityCard.querySelector('#btn-purge-all-flagged')?.addEventListener('click', async () => {
      try {
        const res = await apiFetch('/api/responses/delete-flagged?mode=all_flagged', { method: 'POST' });
        showToast(`${res.deleted_count} şüpheli/rastgele yanıt silindi.`, 'ok');
        onDataChanged();
        refresh();
      } catch (err) {
        showToast(err.message, 'error');
      }
    });
    els.qualityCard.querySelectorAll('.btn-del-one-flagged').forEach((btn) => {
      btn.addEventListener('click', async () => {
        try {
          await apiFetch(`/api/responses/${btn.dataset.id}`, { method: 'DELETE' });
          showToast('Kayıt silindi.', 'ok');
          onDataChanged();
          refresh();
        } catch (err) {
          showToast(err.message, 'error');
        }
      });
    });
  }

  function renderRadarSvg(dimensions) {
    const cx = 240;
    const cy = 152;
    const R = 104;
    const angles = [-Math.PI / 2, 0, Math.PI / 2, Math.PI]; // A(top), B(right), C(bottom), D(left)
    const pt = (ang, val) => {
      const r = (Math.max(0, Math.min(5, val)) / 5) * R;
      return [cx + r * Math.cos(ang), cy + r * Math.sin(ang)];
    };

    const rings = [1, 2, 3, 4, 5]
      .map((lv) => {
        const pts = angles.map((a) => pt(a, lv).map((v) => v.toFixed(1)).join(',')).join(' ');
        const stroke = lv === 3 ? '#B4690E' : '#DFDCD2';
        const dash = lv === 3 ? 'stroke-dasharray="4 3"' : '';
        return `<polygon points="${pts}" fill="none" stroke="${stroke}" stroke-width="${lv === 5 ? 1.4 : 1}" ${dash} />
                <text x="${cx + 4}" y="${cy - (lv / 5) * R + 3}" font-size="9.5" fill="#7C848D" font-family="JetBrains Mono, monospace">${lv}</text>`;
      })
      .join('');

    const axes = angles
      .map((a) => {
        const [x, y] = pt(a, 5);
        return `<line x1="${cx}" y1="${cy}" x2="${x.toFixed(1)}" y2="${y.toFixed(1)}" stroke="#DFDCD2" stroke-width="1" />`;
      })
      .join('');

    const dataPts = dimensions.map((d, i) => pt(angles[i], d.mean ?? 0));
    const polyStr = dataPts.map((p) => p.map((v) => v.toFixed(1)).join(',')).join(' ');
    const dots = dataPts
      .map((p, i) => {
        const d = dimensions[i];
        return `<circle cx="${p[0].toFixed(1)}" cy="${p[1].toFixed(1)}" r="5" fill="#0F6B75" stroke="#FFFFFF" stroke-width="2">
                  <title>${escapeHtml(d.code + '. ' + d.title)}: ${d.mean ?? '—'}</title>
                </circle>`;
      })
      .join('');

    const labels = [
      { x: cx, y: 20, anchor: 'middle', d: dimensions[0] },
      { x: cx + R + 14, y: cy - 4, anchor: 'start', d: dimensions[1] },
      { x: cx, y: cy + R + 22, anchor: 'middle', d: dimensions[2] },
      { x: cx - R - 14, y: cy - 4, anchor: 'end', d: dimensions[3] },
    ]
      .map(({ x, y, anchor, d }) => {
        const mTxt = d?.mean !== null && d?.mean !== undefined ? `x̄ ${d.mean.toFixed(2)}` : '—';
        return `<text x="${x}" y="${y}" text-anchor="${anchor}" font-size="11" font-weight="600" fill="#181C20">${escapeHtml(d.code + '. ' + d.short_title)}</text>
                <text x="${x}" y="${y + 14}" text-anchor="${anchor}" font-size="10.5" font-weight="700" fill="#0F6B75" font-family="JetBrains Mono, monospace">${mTxt}</text>`;
      })
      .join('');

    els.radarChart.innerHTML = `
      <svg viewBox="0 0 480 308" width="100%" aria-label="Alt Boyut Radar Grafiği">
        ${rings}${axes}
        <polygon points="${polyStr}" fill="rgba(15,107,117,0.22)" stroke="#0F6B75" stroke-width="2.5" stroke-linejoin="round" />
        ${dots}${labels}
      </svg>`;
  }

  function renderBoxPlotSvg(dimensions, pedOverall) {
    const groups = [
      ...dimensions.map((d) => ({ code: `Boyut ${d.code}`, sub: d.short_title, ...d })),
      { code: 'Genel K2', sub: 'Kısım 2 Ort.', ...pedOverall },
    ];
    const W = 500;
    const H = 308;
    const padL = 46;
    const padR = 20;
    const padT = 26;
    const padB = 54;
    const plotW = W - padL - padR;
    const plotH = H - padT - padB;
    const yScale = (v) => padT + ((5 - Math.max(1, Math.min(5, v))) / 4) * plotH;

    const grid = [1, 2, 3, 4, 5]
      .map((lv) => {
        const y = yScale(lv);
        const dash = lv === 3 ? 'stroke-dasharray="4 3"' : '';
        const col = lv === 3 ? '#B4690E' : '#EAE7DF';
        return `<line x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}" stroke="${col}" stroke-width="1" ${dash} />
                <text x="${padL - 8}" y="${(y + 4).toFixed(1)}" text-anchor="end" font-size="10.5" fill="#5A626A" font-family="JetBrains Mono, monospace">${lv}.0</text>`;
      })
      .join('');

    const step = plotW / groups.length;
    const boxes = groups
      .map((g, i) => {
        const cx = padL + step * (i + 0.5);
        const bw = 34;
        const lbl = `<text x="${cx.toFixed(1)}" y="${H - 28}" text-anchor="middle" font-size="11" font-weight="600" fill="#181C20">${escapeHtml(g.code)}</text>
                     <text x="${cx.toFixed(1)}" y="${H - 13}" text-anchor="middle" font-size="9.5" fill="#5A626A" font-family="JetBrains Mono, monospace">${g.mean !== null ? 'x̄ ' + g.mean.toFixed(2) : '—'}</text>`;
        if (g.q1 === null || g.q3 === null) return lbl;
        const yWHi = yScale(g.whisker_high ?? g.max);
        const yWLo = yScale(g.whisker_low ?? g.min);
        const yQ3 = yScale(g.q3);
        const yQ1 = yScale(g.q1);
        const yMed = yScale(g.median);
        const yMean = yScale(g.mean);
        const boxH = Math.max(3, yQ1 - yQ3);
        const col = i === groups.length - 1 ? '#0E7A5F' : '#0F6B75';
        const outSvg = (g.outliers || [])
          .map((ov) => `<circle cx="${cx.toFixed(1)}" cy="${yScale(ov).toFixed(1)}" r="3.5" fill="none" stroke="#B42318" stroke-width="1.6"><title>Aykırı: ${ov}</title></circle>`)
          .join('');
        return `
          <line x1="${cx.toFixed(1)}" y1="${yWHi.toFixed(1)}" x2="${cx.toFixed(1)}" y2="${yWLo.toFixed(1)}" stroke="${col}" stroke-width="1.6" />
          <line x1="${(cx - 10).toFixed(1)}" y1="${yWHi.toFixed(1)}" x2="${(cx + 10).toFixed(1)}" y2="${yWHi.toFixed(1)}" stroke="${col}" stroke-width="1.6" />
          <line x1="${(cx - 10).toFixed(1)}" y1="${yWLo.toFixed(1)}" x2="${(cx + 10).toFixed(1)}" y2="${yWLo.toFixed(1)}" stroke="${col}" stroke-width="1.6" />
          <rect x="${(cx - bw / 2).toFixed(1)}" y="${yQ3.toFixed(1)}" width="${bw}" height="${boxH.toFixed(1)}" rx="3" fill="rgba(15,107,117,0.22)" stroke="${col}" stroke-width="1.8">
            <title>${escapeHtml(g.code)}: Min=${g.min}, Q1=${g.q1}, Med=${g.median}, Ort=${g.mean}, Q3=${g.q3}, Maks=${g.max}</title>
          </rect>
          <line x1="${(cx - bw / 2).toFixed(1)}" y1="${yMed.toFixed(1)}" x2="${(cx + bw / 2).toFixed(1)}" y2="${yMed.toFixed(1)}" stroke="#181C20" stroke-width="2.4" />
          <circle cx="${cx.toFixed(1)}" cy="${yMean.toFixed(1)}" r="3.8" fill="#B4690E" stroke="#FFFFFF" stroke-width="1.2" />
          ${outSvg}${lbl}`;
      })
      .join('');

    els.boxPlotChart.innerHTML = `
      <svg viewBox="0 0 ${W} ${H}" width="100%" aria-label="Alt Boyut Kutu Grafiği">
        ${grid}${boxes}
        <text x="${W - padR}" y="14" text-anchor="end" font-size="9.5" fill="#5A626A">― Medyan · ● Ortalama · ○ Aykırı (1.5×IQR)</text>
      </svg>`;
  }

  function renderDivergingLikertSvg(targetEl, items, isSus = false) {
    const rowH = 26;
    const padT = 26;
    const padB = 28;
    const padL = 78;
    const padR = 68;
    const W = 720;
    const H = padT + items.length * rowH + padB;
    const trackW = W - padL - padR;
    const centerX = padL + trackW / 2;
    const scale = (trackW / 2) / 100; // 100% max left or right

    const header = `
      <text x="${centerX - 110}" y="15" text-anchor="middle" font-size="10.5" font-weight="600" fill="#B42318">← Katılmıyorum (1–2)</text>
      <text x="${centerX}" y="15" text-anchor="middle" font-size="10.5" font-weight="600" fill="#7C848D">Kararsız (3)</text>
      <text x="${centerX + 110}" y="15" text-anchor="middle" font-size="10.5" font-weight="600" fill="#0F6B75">Katılıyorum (4–5) →</text>
      <line x1="${centerX}" y1="${padT - 4}" x2="${centerX}" y2="${H - padB + 4}" stroke="#8C939B" stroke-dasharray="3 2" stroke-width="1.2" />
    `;

    const rows = items
      .map((it, idx) => {
        const y = padT + idx * rowH;
        const p1 = it.percentages[1] || 0;
        const p2 = it.percentages[2] || 0;
        const p3 = it.percentages[3] || 0;
        const p4 = it.percentages[4] || 0;
        const p5 = it.percentages[5] || 0;
        const half3 = p3 / 2;
        const barY = y + 4;
        const barH = 16;

        // Left of center: half of 3, then 2, then 1
        const x3L = centerX - half3 * scale;
        const x2 = x3L - p2 * scale;
        const x1 = x2 - p1 * scale;
        // Right of center: half of 3, then 4, then 5
        const x4 = centerX + half3 * scale;
        const x5 = x4 + p4 * scale;

        const tag = isSus ? `${it.id.toUpperCase()} ${it.is_reverse ? '(−)' : '(+)'}` : `${it.id.toUpperCase()} [${it.dimension}]`;
        const tagFill = it.is_reverse ? '#B4690E' : '#181C20';

        return `
          <text x="${padL - 8}" y="${y + 16}" text-anchor="end" font-size="10.5" font-weight="600" fill="${tagFill}" font-family="JetBrains Mono, monospace">${escapeHtml(tag)}</text>
          ${p1 ? `<rect x="${x1.toFixed(1)}" y="${barY}" width="${(p1 * scale).toFixed(1)}" height="${barH}" fill="${LIKERT_COLORS[1]}"><title>${escapeHtml(it.id.toUpperCase())} — 1: %${p1}</title></rect>` : ''}
          ${p2 ? `<rect x="${x2.toFixed(1)}" y="${barY}" width="${(p2 * scale).toFixed(1)}" height="${barH}" fill="${LIKERT_COLORS[2]}"><title>${escapeHtml(it.id.toUpperCase())} — 2: %${p2}</title></rect>` : ''}
          ${p3 ? `<rect x="${x3L.toFixed(1)}" y="${barY}" width="${(p3 * scale).toFixed(1)}" height="${barH}" fill="${LIKERT_COLORS[3]}"><title>${escapeHtml(it.id.toUpperCase())} — 3: %${p3}</title></rect>` : ''}
          ${p4 ? `<rect x="${x4.toFixed(1)}" y="${barY}" width="${(p4 * scale).toFixed(1)}" height="${barH}" fill="${LIKERT_COLORS[4]}"><title>${escapeHtml(it.id.toUpperCase())} — 4: %${p4}</title></rect>` : ''}
          ${p5 ? `<rect x="${x5.toFixed(1)}" y="${barY}" width="${(p5 * scale).toFixed(1)}" height="${barH}" fill="${LIKERT_COLORS[5]}"><title>${escapeHtml(it.id.toUpperCase())} — 5: %${p5}</title></rect>` : ''}
          <text x="${W - 6}" y="${y + 16}" text-anchor="end" font-size="10.5" font-weight="600" fill="#181C20" font-family="JetBrains Mono, monospace">${it.mean !== null ? 'x̄ ' + it.mean.toFixed(2) : '—'}</text>
        `;
      })
      .join('');

    const axisY = H - padB + 14;
    const ticks = [-100, -50, 0, 50, 100]
      .map((v) => `<text x="${(centerX + v * scale).toFixed(1)}" y="${axisY}" text-anchor="middle" font-size="9.5" fill="#7C848D">${Math.abs(v)}%</text>`)
      .join('');

    targetEl.innerHTML = `<svg viewBox="0 0 ${W} ${H}" width="100%" aria-label="Ayrışan Yığılmış Likert Grafiği">${header}${rows}${ticks}</svg>`;
  }

  function renderCorrelationHeatmapSvg(corr) {
    const vars = corr.variables || [];
    const mat = corr.matrix || [];
    const n = vars.length;
    const cell = 56;
    const padL = 92;
    const padT = 36;
    const W = padL + n * cell + 20;
    const H = padT + n * cell + 34;

    const colorFor = (v) => {
      if (v === null || v === undefined) return '#F2F1EC';
      const c = Math.max(-1, Math.min(1, v));
      if (c >= 0) {
        const a = 0.08 + 0.78 * c;
        return `rgba(15, 107, 117, ${a.toFixed(2)})`;
      }
      const a = 0.08 + 0.78 * Math.abs(c);
      return `rgba(180, 35, 24, ${a.toFixed(2)})`;
    };

    let cells = '';
    for (let i = 0; i < n; i++) {
      cells += `<text x="${padL + i * cell + cell / 2}" y="${padT - 10}" text-anchor="middle" font-size="11" font-weight="600" fill="#181C20">${escapeHtml(vars[i].code)}</text>`;
      cells += `<text x="${padL - 8}" y="${padT + i * cell + cell / 2 + 4}" text-anchor="end" font-size="11" font-weight="600" fill="#181C20">${escapeHtml(vars[i].label)}</text>`;
      for (let j = 0; j < n; j++) {
        const item = mat[i][j];
        const rho = item?.rho;
        const p = item?.p;
        const x = padL + j * cell;
        const y = padT + i * cell;
        const txtCol = rho !== null && Math.abs(rho) > 0.55 ? '#FFFFFF' : '#181C20';
        const star = i !== j && p !== null && p < 0.01 ? '**' : i !== j && p !== null && p < 0.05 ? '*' : '';
        cells += `
          <rect x="${x + 1.5}" y="${y + 1.5}" width="${cell - 3}" height="${cell - 3}" rx="4" fill="${colorFor(rho)}" stroke="#FFFFFF" stroke-width="1">
            <title>${escapeHtml(vars[i].label)} × ${escapeHtml(vars[j].label)}: Spearman ρ=${rho ?? '—'} (p=${p ?? '—'}, n=${item?.n ?? 0})</title>
          </rect>
          <text x="${x + cell / 2}" y="${y + cell / 2 + 3}" text-anchor="middle" font-size="11.5" font-weight="700" fill="${txtCol}" font-family="JetBrains Mono, monospace">${rho !== null && rho !== undefined ? rho.toFixed(2) : '—'}</text>
          ${star ? `<text x="${x + cell / 2}" y="${y + cell - 7}" text-anchor="middle" font-size="9.5" font-weight="700" fill="${txtCol}">${star}</text>` : ''}`;
      }
    }

    els.corrHeatmap.innerHTML = `
      <svg viewBox="0 0 ${W} ${H}" width="100%" aria-label="Spearman Korelasyon Isı Haritası">
        ${cells}
        <text x="${padL}" y="${H - 10}" font-size="9.5" fill="#5A626A">* p &lt; 0.05 · ** p &lt; 0.01 · Yeşil/Mavi: pozitif, Kırmızı: negatif ilişki</text>
      </svg>`;
  }

  function renderScatterSvg(scatter) {
    const pts = scatter.points || [];
    const reg = scatter.regression || {};
    const W = 480;
    const H = 318;
    const padL = 50;
    const padR = 20;
    const padT = 26;
    const padB = 46;
    const pw = W - padL - padR;
    const ph = H - padT - padB;
    const xS = (v) => padL + ((Math.max(1, Math.min(5, v)) - 1) / 4) * pw;
    const yS = (v) => padT + ((100 - Math.max(0, Math.min(100, v))) / 100) * ph;

    let grid = '';
    for (let x = 1; x <= 5; x++) {
      const px = xS(x);
      grid += `<line x1="${px}" y1="${padT}" x2="${px}" y2="${padT + ph}" stroke="#EAE7DF" />
               <text x="${px}" y="${padT + ph + 16}" text-anchor="middle" font-size="10" fill="#5A626A" font-family="JetBrains Mono, monospace">${x}.0</text>`;
    }
    for (let y = 0; y <= 100; y += 20) {
      const py = yS(y);
      grid += `<line x1="${padL}" y1="${py}" x2="${padL + pw}" y2="${py}" stroke="#EAE7DF" />
               <text x="${padL - 8}" y="${py + 3}" text-anchor="end" font-size="10" fill="#5A626A" font-family="JetBrains Mono, monospace">${y}</text>`;
    }
    // Reference SUS=68 line
    grid += `<line x1="${padL}" y1="${yS(68).toFixed(1)}" x2="${padL + pw}" y2="${yS(68).toFixed(1)}" stroke="#8C939B" stroke-dasharray="4 3" />
             <text x="${padL + pw - 2}" y="${(yS(68) - 4).toFixed(1)}" text-anchor="end" font-size="9.5" fill="#5A626A">SUS Ref (68)</text>`;

    // Regression line
    let regLine = '';
    if (reg.slope !== null && reg.intercept !== null) {
      const x1 = 1.0;
      const x2 = 5.0;
      const y1 = Math.max(0, Math.min(100, reg.slope * x1 + reg.intercept));
      const y2 = Math.max(0, Math.min(100, reg.slope * x2 + reg.intercept));
      regLine = `<line x1="${xS(x1).toFixed(1)}" y1="${yS(y1).toFixed(1)}" x2="${xS(x2).toFixed(1)}" y2="${yS(y2).toFixed(1)}" stroke="#0F6B75" stroke-width="2.2" stroke-dasharray="6 3" />`;
    }

    const dots = pts
      .map((p) => {
        const fill = p.quality_flag === 'random' ? '#B42318' : p.quality_flag === 'suspicious' ? '#B4690E' : '#0F6B75';
        const r = p.quality_flag === 'clean' ? 5 : 6;
        return `<circle cx="${xS(p.ped_mean).toFixed(1)}" cy="${yS(p.sus_score).toFixed(1)}" r="${r}" fill="${fill}" fill-opacity="0.82" stroke="#FFFFFF" stroke-width="1.3">
                  <title>${escapeHtml(p.label)}: Kısım 2=${p.ped_mean}, SUS=${p.sus_score} (${p.quality_flag})</title>
                </circle>`;
      })
      .join('');

    const regLabel =
      reg.r !== null
        ? `r = ${reg.r.toFixed(2)} · R² = ${reg.r2.toFixed(2)} · p = ${fmtP(reg.p)}`
        : 'Regresyon için en az 3 tam yanıt gerekir';

    els.scatterChart.innerHTML = `
      <svg viewBox="0 0 ${W} ${H}" width="100%" aria-label="Pedagojik Ortalama vs SUS Saçılım Grafiği">
        ${grid}${regLine}${dots}
        <text x="${padL + pw / 2}" y="${H - 8}" text-anchor="middle" font-size="11" font-weight="600" fill="#181C20">Kısım 2 Pedagojik Ortalama (1–5)</text>
        <text x="14" y="${padT + ph / 2}" text-anchor="middle" font-size="11" font-weight="600" fill="#181C20" transform="rotate(-90 14 ${padT + ph / 2})">SUS Skoru (0–100)</text>
        <text x="${padL}" y="15" font-size="10.5" font-weight="600" fill="#0F6B75" font-family="JetBrains Mono, monospace">${escapeHtml(regLabel)}</text>
        <text x="${W - padR}" y="15" text-anchor="end" font-size="9.5" fill="#5A626A">● Tutarlı  ● Şüpheli  ● Rastgele</text>
      </svg>`;
  }

  function renderInferentialTables(ov, inf) {
    const ped = ov.pedagogic;
    const sus = ov.sus;
    const tRows = Object.values(inf.t_tests || {})
      .map(
        (t) => `
        <tr>
          <td><strong>${escapeHtml(t.label)}</strong></td>
          <td class="mono-xs">${t.n}</td>
          <td class="mono-xs">${fmt(t.mean)} ± ${fmt(t.sd)}</td>
          <td class="mono-xs">${t.t !== null ? `t(${t.df}) = ${t.t}` : '—'}</td>
          <td class="mono-xs"><strong>${fmtP(t.p)}</strong></td>
          <td class="mono-xs">${t.cohens_d !== null ? `d = ${t.cohens_d} (${escapeHtml(t.effect_label)})` : '—'}</td>
          <td><span class="pill ${t.significant ? 'pill-ok' : 'pill-neutral'}">${t.significant ? 'Anlamlı' : 'Anlamlı Değil'}</span></td>
        </tr>`
      )
      .join('');

    const kwRows = Object.values(inf.kruskal_wallis || {})
      .map(
        (kw) => `
        <tr>
          <td><strong>${escapeHtml(kw.label)}</strong></td>
          <td class="mono-xs">${kw.k} grup (n=${kw.n})</td>
          <td class="mono-xs">${kw.H !== null ? `H(${kw.df}) = ${kw.H}` : '—'}</td>
          <td class="mono-xs"><strong>${fmtP(kw.p)}</strong></td>
          <td class="mono-xs">${kw.epsilon_sq !== null ? `ε² = ${kw.epsilon_sq}` : '—'}</td>
          <td class="small">${escapeHtml(kw.note)}</td>
        </tr>`
      )
      .join('');

    const mwRows = Object.values(inf.mann_whitney || {})
      .map(
        (mw) => `
        <tr>
          <td><strong>${escapeHtml(mw.label)}</strong></td>
          <td class="mono-xs">Optik: ${mw.n_a} (Med: ${mw.median_a ?? '—'}) · Forms: ${mw.n_b} (Med: ${mw.median_b ?? '—'})</td>
          <td class="mono-xs">${mw.U !== null ? `U = ${mw.U} (z=${mw.z})` : '—'}</td>
          <td class="mono-xs"><strong>${fmtP(mw.p)}</strong></td>
          <td class="mono-xs">${mw.r_effect !== null ? `r = ${mw.r_effect}` : '—'}</td>
          <td class="small">${escapeHtml(mw.note)}</td>
        </tr>`
      )
      .join('');

    const normText = (d) => {
      if (d.skewness === null || d.kurtosis === null) return 'Yetersiz gözlem (n < 4)';
      return Math.abs(d.skewness) <= 1.5 && Math.abs(d.kurtosis) <= 2.0 ? 'Normal dağılıma yakın' : 'Çarpık (non-parametrik önerilir)';
    };

    els.inferentialTables.innerHTML = `
      <div class="table-wrap mb-sm">
        <table class="data-table data-table-compact">
          <thead>
            <tr><th>Ölçek</th><th>n</th><th>Ort. ± SS</th><th>%95 Güven Aralığı</th><th>Medyan (IQR)</th><th>Çarpıklık / Basıklık</th><th>Dağılım</th><th>Cronbach α</th></tr>
          </thead>
          <tbody>
            <tr>
              <td><strong>Kısım 2 — Pedagojik Ölçek</strong></td>
              <td class="mono-xs">${ped.valid_n}</td>
              <td class="mono-xs">${fmt(ped.mean)} ± ${fmt(ped.sd)}</td>
              <td class="mono-xs">${ped.ci95_low !== null ? `[${ped.ci95_low}, ${ped.ci95_high}]` : '—'}</td>
              <td class="mono-xs">${fmt(ped.median)} (${fmt(ped.iqr)})</td>
              <td class="mono-xs">${fmt(ped.skewness, 2)} / ${fmt(ped.kurtosis, 2)}</td>
              <td class="small">${normText(ped)}</td>
              <td class="mono-xs"><strong>${ped.cronbach_alpha ?? '—'}</strong> (${escapeHtml(ped.alpha_label)})</td>
            </tr>
            <tr>
              <td><strong>Kısım 3 — SUS Genel</strong></td>
              <td class="mono-xs">${sus.valid_n}</td>
              <td class="mono-xs">${fmt(sus.mean, 1)} ± ${fmt(sus.sd, 1)}</td>
              <td class="mono-xs">${sus.ci95_low !== null ? `[${sus.ci95_low}, ${sus.ci95_high}]` : '—'}</td>
              <td class="mono-xs">${fmt(sus.median, 1)} (${fmt(sus.iqr, 1)})</td>
              <td class="mono-xs">${fmt(sus.skewness, 2)} / ${fmt(sus.kurtosis, 2)}</td>
              <td class="small">${normText(sus)}</td>
              <td class="mono-xs"><strong>${sus.cronbach_alpha ?? '—'}</strong> (${escapeHtml(sus.alpha_label)})</td>
            </tr>
            <tr>
              <td class="muted">↳ SUS Kullanılabilirlik (8 madde) / Öğrenilebilirlik (S4, S10)</td>
              <td class="mono-xs">${sus.valid_n}</td>
              <td colspan="6" class="mono-xs">Kullanılabilirlik: <strong>${fmt(sus.usability_mean, 1)} ± ${fmt(sus.usability_sd, 1)}</strong> · Öğrenilebilirlik: <strong>${fmt(sus.learnability_mean, 1)} ± ${fmt(sus.learnability_sd, 1)}</strong> (Lewis &amp; Sauro, 2009)</td>
            </tr>
          </tbody>
        </table>
      </div>

      <h5 class="sub-heading mt-md">Tek Örneklem t-Testi (Referans Karşılaştırmaları)</h5>
      <div class="table-wrap mb-sm">
        <table class="data-table data-table-compact">
          <thead><tr><th>Hipotez Testi</th><th>n</th><th>Ort. ± SS</th><th>t (df)</th><th>p</th><th>Cohen's d</th><th>Karar</th></tr></thead>
          <tbody>${tRows}</tbody>
        </table>
      </div>

      <h5 class="sub-heading mt-md">Grup Farkı Testleri — Kruskal-Wallis H (Non-Parametrik)</h5>
      <div class="table-wrap mb-sm">
        <table class="data-table data-table-compact">
          <thead><tr><th>Karşılaştırma</th><th>Grup / n</th><th>H (df)</th><th>p</th><th>Etki (ε²)</th><th>Yorum</th></tr></thead>
          <tbody>${kwRows}</tbody>
        </table>
      </div>

      <h5 class="sub-heading mt-md">Ölçüm Eşdeğerliği — Mann-Whitney U (Optik Okuyucu vs. Google Forms)</h5>
      <div class="table-wrap">
        <table class="data-table data-table-compact">
          <thead><tr><th>Ölçek</th><th>Gruplar &amp; Medyan</th><th>U (z)</th><th>p</th><th>Etki (r)</th><th>Yorum</th></tr></thead>
          <tbody>${mwRows}</tbody>
        </table>
      </div>
    `;
  }

  function renderStats(data) {
    const ov = data.overview;
    const dq = data.data_quality || {};
    if (!ov.pool_total) {
      els.emptyState.classList.remove('hidden');
      els.content.classList.add('hidden');
      return;
    }
    els.emptyState.classList.add('hidden');
    els.content.classList.remove('hidden');

    // KPI Cards
    els.kpiGrid.innerHTML = `
      <div class="kpi-card">
        <div class="kpi-label">Analiz Edilen Yanıt (N)</div>
        <div class="kpi-value">${ov.total_responses}</div>
        <div class="kpi-sub">Optik: ${ov.optik_total} · Forms: ${ov.source_counts.google_forms}${ov.excluded_by_quality ? ` · <strong>${ov.excluded_by_quality} rastgele hariç</strong>` : ''}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">Kısım 2 Pedagojik Ort.</div>
        <div class="kpi-value accent">${ov.pedagogic.mean !== null ? `${ov.pedagogic.mean.toFixed(2)} / 5` : '—'}</div>
        <div class="kpi-sub">%95 GA: ${ov.pedagogic.ci95_low !== null ? `[${ov.pedagogic.ci95_low}, ${ov.pedagogic.ci95_high}]` : '—'} · Med: ${fmt(ov.pedagogic.median)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">SUS Kullanılabilirlik</div>
        <div class="kpi-value accent">${ov.sus.mean !== null ? ov.sus.mean.toFixed(1) : '—'}</div>
        <div class="kpi-sub">Not: <strong>${escapeHtml(ov.sus.grade)}</strong> · ${escapeHtml(ov.sus.adjective)} (%95 GA: ${ov.sus.ci95_low !== null ? `${ov.sus.ci95_low}–${ov.sus.ci95_high}` : '—'})</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">Cronbach Alfa (α)</div>
        <div class="kpi-value" style="font-size:20px;padding-top:6px;">
          P: ${ov.pedagogic.cronbach_alpha ?? '—'} <span class="muted" style="font-size:14px;">|</span> S: ${ov.sus.cronbach_alpha ?? '—'}
        </div>
        <div class="kpi-sub">P: ${escapeHtml(ov.pedagogic.alpha_label)} · S: ${escapeHtml(ov.sus.alpha_label)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">Veri Kalitesi (Ters Madde)</div>
        <div class="kpi-value" style="font-size:20px;padding-top:6px;">
          <span style="color:var(--ok);">${dq.counts?.clean ?? 0}</span> / <span style="color:var(--warn);">${dq.counts?.suspicious ?? 0}</span> / <span style="color:var(--danger);">${dq.counts?.random ?? 0}</span>
        </div>
        <div class="kpi-sub">Tutarlı / Şüpheli / Rastgele</div>
      </div>`;

    renderQualityPanel(dq);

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

    // Kısım 2 Radar + Box Plot + Diverging Stacked Likert
    renderRadarSvg(data.pedagogic.dimensions);
    renderBoxPlotSvg(data.pedagogic.dimensions, ov.pedagogic);
    renderDivergingLikertSvg(els.divergingPed, data.pedagogic.items, false);

    els.pedTable.innerHTML = data.pedagogic.items
      .map((it) => {
        const rCell = it.corrected_r !== null && it.corrected_r !== undefined
          ? `<span class="${it.corrected_r < 0.3 ? 'pill pill-warn' : ''}">${it.corrected_r.toFixed(2)}</span>`
          : '—';
        return `
        <tr>
          <td class="mono-xs"><strong>${it.id.toUpperCase()}</strong></td>
          <td><span class="pill pill-accent">${it.dimension}</span></td>
          <td style="max-width:400px;">${escapeHtml(it.label)}</td>
          <td class="mono-xs">${it.n}</td>
          <td class="mono-xs"><strong>${it.mean !== null ? it.mean.toFixed(2) : '—'}</strong></td>
          <td class="mono-xs">${it.sd !== null ? it.sd.toFixed(2) : '—'}</td>
          <td class="mono-xs">${it.median !== null ? it.median.toFixed(1) : '—'}</td>
          <td class="mono-xs">${rCell}</td>
          <td class="mono-xs">${it.agree_pct}%</td>
        </tr>`;
      })
      .join('');

    // SUS Benchmark Gauge
    const sMean = ov.sus.mean;
    const markerX = sMean !== null ? 20 + (Math.max(0, Math.min(100, sMean)) / 100) * 460 : 20;
    els.susGauge.innerHTML = `
      <svg viewBox="0 0 500 132" width="100%" aria-label="SUS Benchmark Ölçeği">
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
        Kullanılabilirlik (8 madde): <strong>${fmt(ov.sus.usability_mean, 1)}</strong> · Öğrenilebilirlik (S4, S10): <strong>${fmt(ov.sus.learnability_mean, 1)}</strong> · Derece: <strong>${escapeHtml(ov.sus.grade)} (${escapeHtml(ov.sus.adjective)})</strong>
      </div>`;

    // SUS Histogram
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

    // SUS Diverging Likert + Table
    renderDivergingLikertSvg(els.divergingSus, data.sus.items, true);
    els.susTable.innerHTML = data.sus.items
      .map((it) => {
        const rCell = it.corrected_r !== null && it.corrected_r !== undefined
          ? `<span class="${it.corrected_r < 0.3 ? 'pill pill-warn' : ''}">${it.corrected_r.toFixed(2)}</span>`
          : '—';
        return `
        <tr>
          <td class="mono-xs"><strong>${it.id.toUpperCase()}</strong></td>
          <td><span class="pill ${it.polarity === 'positive' ? 'pill-ok' : 'pill-warn'}">${it.polarity === 'positive' ? 'Olumlu +' : 'Ters −'}</span></td>
          <td style="max-width:340px;">${escapeHtml(it.label)}</td>
          ${[1, 2, 3, 4, 5].map((k) => `<td class="mono-xs">${it.counts[k]}</td>`).join('')}
          <td class="mono-xs"><strong>${it.mean !== null ? it.mean.toFixed(2) : '—'}</strong></td>
          <td class="mono-xs">${it.reversed_mean !== null ? it.reversed_mean.toFixed(2) : '—'}</td>
          <td class="mono-xs">${it.sd !== null ? it.sd.toFixed(2) : '—'}</td>
          <td class="mono-xs">${rCell}</td>
        </tr>`;
      })
      .join('');

    // Inferential Charts & Tables
    if (data.inferential) {
      renderCorrelationHeatmapSvg(data.inferential.correlation);
      renderScatterSvg(data.inferential.scatter);
      renderInferentialTables(ov, data.inferential);
    }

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
