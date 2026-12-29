/** Shared API client, Android WebView bridge, toast helpers, and client-side OMR/SUS calculations. */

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
  }, 3400);
}

export function escapeHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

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

export function classifyBoxesClient(boxes, schema, threshold) {
  const byQ = new Map();
  for (const b of boxes) {
    if (!byQ.has(b.question_id)) byQ.set(b.question_id, []);
    byQ.get(b.question_id).push(b);
  }
  const answers = {};
  const statusMap = {};
  const lowUpper = threshold + 0.10;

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
        answers[q.id] = null;
        statusMap[q.id] = { status: 'empty', marked_count: 0, max_score: maxSc };
      } else if (marked.length === 1) {
        const chosen = marked[0];
        answers[q.id] = chosen.option_value;
        const second = qBoxes.filter((b) => b.id !== chosen.id).reduce((m, b) => Math.max(m, b.score), 0);
        const st =
          chosen.score < lowUpper || (second >= threshold * 0.78 && chosen.score - second < 0.08)
            ? 'low_confidence'
            : 'ok';
        statusMap[q.id] = { status: st, marked_count: 1, max_score: maxSc };
      } else {
        const sorted = marked.slice().sort((a, b) => b.score - a.score);
        answers[q.id] = sorted[0].option_value;
        const st = sorted[0].score >= 0.45 && sorted[0].score - sorted[1].score >= 0.28 ? 'low_confidence' : 'conflict';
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
