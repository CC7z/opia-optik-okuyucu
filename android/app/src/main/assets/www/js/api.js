/** Shared API client, Android WebView bridge, PNG chart exporter, toast helpers, and client-side OMR/SUS/quality math. */

const _androidPending = new Map();
let _androidReqSeq = 1;

if (typeof window !== 'undefined') {
  window.__opiaResolve = (reqId, ok, payloadJson) => {
    const entry = _androidPending.get(reqId);
    if (!entry) return;
    _androidPending.delete(reqId);
    if (ok) {
      try {
        entry.resolve(JSON.parse(payloadJson));
      } catch {
        entry.resolve(payloadJson);
      }
    } else {
      let msg = payloadJson || 'İşlem başarısız';
      try {
        const parsed = JSON.parse(payloadJson);
        if (parsed && parsed.detail) msg = parsed.detail;
      } catch {
        /* raw message */
      }
      entry.reject(new Error(msg));
    }
  };
}

function fileToBase64(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const res = String(reader.result || '');
      const comma = res.indexOf(',');
      resolve(comma >= 0 ? res.slice(comma + 1) : res);
    };
    reader.onerror = () => reject(new Error('Dosya okunamadı.'));
    reader.readAsDataURL(file);
  });
}

async function serializeBodyForAndroid(body) {
  if (!body) return '';
  if (typeof body === 'string') return body;
  if (body instanceof FormData) {
    const fields = {};
    const files = [];
    for (const [k, v] of body.entries()) {
      if (typeof File !== 'undefined' && v instanceof File) {
        const b64 = await fileToBase64(v);
        files.push({ field: k, name: v.name || 'dosya', type: v.type || '', base64: b64 });
      } else {
        fields[k] = String(v);
      }
    }
    return JSON.stringify({ __multipart: true, fields, files });
  }
  return JSON.stringify(body);
}

export async function apiFetch(url, options = {}) {
  if (typeof window !== 'undefined' && window.AndroidNative) {
    const method = (options.method || 'GET').toUpperCase();
    const serialized = await serializeBodyForAndroid(options.body);
    const reqId = `req_${_androidReqSeq++}`;
    return new Promise((resolve, reject) => {
      _androidPending.set(reqId, { resolve, reject });
      try {
        window.AndroidNative.invoke(reqId, method, url, serialized);
      } catch (err) {
        _androidPending.delete(reqId);
        reject(new Error(err?.message || String(err)));
      }
    });
  }

  const res = await fetch(url, options);
  if (!res.ok) {
    let msg = `İstek başarısız (${res.status})`;
    try {
      const data = await res.json();
      if (data && data.detail) msg = data.detail;
    } catch {
      /* ignore json parse failure */
    }
    throw new Error(msg);
  }
  return res.json();
}

export function triggerDownload(url, fallbackName = '') {
  if (typeof window !== 'undefined' && window.AndroidNative) {
    window.AndroidNative.download(url, fallbackName);
    return;
  }
  window.location.href = url;
}

export function exportSvgAsPng(svgEl, filename = 'opia_grafik.png') {
  if (!svgEl) return;
  try {
    const clone = svgEl.cloneNode(true);
    const vb = svgEl.viewBox?.baseVal;
    const w = vb && vb.width ? vb.width : svgEl.getBoundingClientRect().width || 640;
    const h = vb && vb.height ? vb.height : svgEl.getBoundingClientRect().height || 360;
    clone.setAttribute('xmlns', 'http://www.w3.org/2000/svg');
    clone.setAttribute('width', String(w));
    clone.setAttribute('height', String(h));

    const svgText = new XMLSerializer().serializeToString(clone);
    const svgBlob = new Blob([svgText], { type: 'image/svg+xml;charset=utf-8' });
    const url = URL.createObjectURL(svgBlob);
    const img = new Image();
    img.onload = () => {
      const scale = 2.5;
      const canvas = document.createElement('canvas');
      canvas.width = Math.round(w * scale);
      canvas.height = Math.round(h * scale);
      const ctx = canvas.getContext('2d');
      ctx.fillStyle = '#FFFFFF';
      ctx.fillRect(0, 0, canvas.width, canvas.height);
      ctx.scale(scale, scale);
      ctx.drawImage(img, 0, 0, w, h);
      URL.revokeObjectURL(url);

      const dataUrl = canvas.toDataURL('image/png');
      if (typeof window !== 'undefined' && window.AndroidNative && typeof window.AndroidNative.downloadBase64 === 'function') {
        const b64 = dataUrl.slice(dataUrl.indexOf(',') + 1);
        window.AndroidNative.downloadBase64(b64, filename, 'image/png');
      } else {
        const a = document.createElement('a');
        a.href = dataUrl;
        a.download = filename;
        document.body.appendChild(a);
        a.click();
        a.remove();
      }
      showToast(`${filename} indirildi.`, 'ok');
    };
    img.onerror = () => {
      URL.revokeObjectURL(url);
      showToast('Grafik PNG olarak dönüştürülemedi.', 'error');
    };
    img.src = url;
  } catch (err) {
    showToast(`Grafik indirme hatası: ${err.message}`, 'error');
  }
}

export function showToast(message, type = 'info') {
  const host = document.getElementById('toast-container');
  const el = document.createElement('div');
  el.className = `toast ${type}`;
  el.textContent = message;
  host.appendChild(el);
  setTimeout(() => {
    el.style.opacity = '0';
    el.style.transition = 'opacity 0.2s';
    setTimeout(() => el.remove(), 220);
  }, 3600);
}

export function escapeHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

export const DECLINED_CONSENT = 'Hayır, katılmak istemiyorum.';

export function computeSusClient(answers, schema) {
  if (!schema) return null;
  let total = 0;
  for (const q of schema.questions) {
    if (q.section !== 3) continue;
    const v = Number(answers[q.id]);
    if (!Number.isInteger(v) || v < 1 || v > 5) return null;
    total += q.polarity === 'positive' ? v - 1 : 5 - v;
  }
  return Math.round(total * 2.5 * 100) / 100;
}

export function computePedagogicMeanClient(answers, schema) {
  if (!schema) return null;
  const vals = [];
  for (const q of schema.questions) {
    if (q.section !== 2) continue;
    const v = Number(answers[q.id]);
    if (Number.isInteger(v) && v >= 1 && v <= 5) vals.push(v);
  }
  if (!vals.length) return null;
  return Math.round((vals.reduce((a, b) => a + b, 0) / vals.length) * 100) / 100;
}

function stdevClient(arr) {
  if (arr.length < 2) return 0;
  const m = arr.reduce((a, b) => a + b, 0) / arr.length;
  const v = arr.reduce((acc, x) => acc + (x - m) ** 2, 0) / (arr.length - 1);
  return Math.sqrt(v);
}

export function analyzeQualityClient(answers, schema) {
  const num = (id) => {
    const v = Number(answers[id]);
    return Number.isInteger(v) && v >= 1 && v <= 5 ? v : null;
  };
  const posIds = ['s1', 's3', 's5', 's7', 's9'];
  const negIds = ['s2', 's4', 's6', 's8', 's10'];
  const sPos = posIds.map(num).filter((v) => v !== null);
  const sNeg = negIds.map(num).filter((v) => v !== null);
  const sAll = ['s1', 's2', 's3', 's4', 's5', 's6', 's7', 's8', 's9', 's10'].map(num).filter((v) => v !== null);
  const pAll = Array.from({ length: 12 }, (_, i) => num(`p${i + 1}`)).filter((v) => v !== null);

  if (sAll.length < 6 && pAll.length < 6) {
    return { flag: 'clean', label: 'Yetersiz Madde', risk_score: 0, pn_discrepancy: null, reasons: [] };
  }

  const posMean = sPos.length ? sPos.reduce((a, b) => a + b, 0) / sPos.length : null;
  const negRevMean = sNeg.length ? sNeg.map((v) => 6 - v).reduce((a, b) => a + b, 0) / sNeg.length : null;
  const pnDisc = posMean !== null && negRevMean !== null ? Math.round(Math.abs(posMean - negRevMean) * 100) / 100 : null;
  const sRawSd = sAll.length >= 2 ? stdevClient(sAll) : null;
  const sRawMean = sAll.length ? sAll.reduce((a, b) => a + b, 0) / sAll.length : null;

  let risk = 0;
  const reasons = [];
  if (pnDisc !== null) {
    if (pnDisc >= 2.0) {
      risk += 45;
      reasons.push(`Ters madde çelişkisi çok yüksek (D_PN=${pnDisc.toFixed(2)}).`);
    } else if (pnDisc >= 1.35) {
      risk += 24;
      reasons.push(`Olumlu ve ters SUS maddeleri arasında belirgin tutarsızlık (D_PN=${pnDisc.toFixed(2)}).`);
    }
  }
  if (sAll.length >= 8 && sRawSd !== null && sRawSd <= 0.45 && Math.abs(sRawMean - 3.0) >= 0.65) {
    risk += 45;
    reasons.push('Düz çizgi (straightlining): olumlu ve ters SUS maddelerine aynı puan verilmiş.');
  }
  const antPairs = [['s3', 's2'], ['s3', 's8'], ['s5', 's6'], ['s7', 's10'], ['p1', 's2']];
  let antCount = 0;
  let strongAnt = 0;
  for (const [a, b] of antPairs) {
    const va = num(a);
    const vb = num(b);
    if (va !== null && vb !== null && ((va >= 4 && vb >= 4) || (va <= 2 && vb <= 2))) {
      antCount++;
      if (Math.abs(va + vb - 6) >= 3) strongAnt++;
    }
  }
  if (antCount >= 3) {
    risk += 38;
    reasons.push(`${antCount} zıt anlamlı madde çiftinde doğrudan çelişki.`);
  } else if (antCount === 2) {
    risk += strongAnt >= 1 ? 20 : 15;
    reasons.push('2 zıt anlamlı madde çiftinde çelişki.');
  } else if (antCount === 1 && strongAnt >= 1) {
    risk += 10;
    reasons.push('Zıt madde çiftinde güçlü çelişki.');
  }

  const pedMean = computePedagogicMeanClient(answers, schema);
  const susScore = computeSusClient(answers, schema);
  if (pedMean !== null && susScore !== null) {
    if ((pedMean >= 4.15 && susScore < 47.5) || (pedMean <= 2.25 && susScore > 75.0)) {
      risk += 25;
      reasons.push(`Ölçekler arası çelişki (Kısım 2: ${pedMean.toFixed(2)}, SUS: ${susScore.toFixed(1)}).`);
    }
  }
  risk = Math.min(100, risk);
  const flag = risk >= 55 ? 'random' : risk >= 28 ? 'suspicious' : 'clean';
  const label = flag === 'random' ? 'Rastgele / Tutarsız' : flag === 'suspicious' ? 'Şüpheli' : 'Tutarlı';
  return { flag, label, risk_score: risk, pn_discrepancy: pnDisc, reasons };
}

export function classifyBoxesClient(boxes, schema, threshold) {
  const byQ = new Map();
  for (const b of boxes) {
    if (!byQ.has(b.question_id)) byQ.set(b.question_id, []);
    byQ.get(b.question_id).push(b);
  }
  const answers = {};
  const statusMap = {};
  const lowUpper = threshold + 0.08;

  for (const q of schema.questions) {
    const qBoxes = (byQ.get(q.id) || []).slice().sort((a, b) => a.option_index - b.option_index);
    const marked = qBoxes.filter((b) => b.score >= threshold);
    const maxSc = qBoxes.reduce((m, b) => Math.max(m, b.score), 0);

    if (q.type === 'multi') {
      answers[q.id] = marked.map((b) => b.option_value);
      let st = 'ok';
      if (marked.length === 0) st = 'empty';
      else if (marked.some((b) => b.score < lowUpper)) st = 'low_confidence';
      statusMap[q.id] = { status: st, marked_count: marked.length, max_score: maxSc };
    } else {
      if (marked.length === 0) {
        const ranked = qBoxes.slice().sort((a, b) => b.score - a.score);
        if (
          q.type === 'likert' &&
          ranked.length >= 2 &&
          ranked[0].score >= Math.max(0.045, threshold * 0.38) &&
          ranked[0].score >= ranked[1].score * 3.5 &&
          ranked[0].score - ranked[1].score >= 0.032
        ) {
          answers[q.id] = ranked[0].option_value;
          statusMap[q.id] = { status: 'low_confidence', marked_count: 1, max_score: maxSc };
        } else {
          answers[q.id] = null;
          statusMap[q.id] = { status: 'empty', marked_count: 0, max_score: maxSc };
        }
      } else if (marked.length === 1) {
        const chosen = marked[0];
        answers[q.id] = chosen.option_value;
        const second = qBoxes.filter((b) => b.id !== chosen.id).reduce((m, b) => Math.max(m, b.score), 0);
        const st =
          chosen.score < lowUpper || (second >= threshold * 0.80 && chosen.score - second < 0.06)
            ? 'low_confidence'
            : 'ok';
        statusMap[q.id] = { status: st, marked_count: 1, max_score: maxSc };
      } else {
        const sorted = marked.slice().sort((a, b) => b.score - a.score);
        const s0 = sorted[0].score;
        const s1 = sorted[1].score;
        answers[q.id] = sorted[0].option_value;
        let st = 'conflict';
        if (s0 >= s1 * 2.1 && s0 - s1 >= 0.14) st = 'ok';
        else if (s0 >= s1 * 1.50 && s0 - s1 >= 0.08) st = 'low_confidence';
        statusMap[q.id] = { status: st, marked_count: marked.length, max_score: maxSc };
      }
    }
  }
  return { answers, statusMap };
}

export function sourceLabel(src) {
  const map = {
    optik_tarama: 'Optik (Tarama)',
    optik_fotograf: 'Optik (Fotoğraf)',
    google_forms: 'Google Forms',
    manuel: 'Manuel',
  };
  return map[src] || src;
}
