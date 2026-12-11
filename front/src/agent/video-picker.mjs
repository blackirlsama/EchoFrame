const PICKER_CLARIFICATION_HINT = /找到了多条视频|尚未找到可确定的目标视频|请先选择视频|要为哪个视频|请明确一个|指定要分析哪条视频|请回复[“"]视频ID[”"]/;
const CANDIDATE_LINE = /^\s*(\d+)\.\s*(.+?)\s*[（(]视频([1-9]\d{0,18})(?:\s*·\s*([^）)]+))?[）)]\s*$/;

export function isVideoPickerClarification(text) {
  return typeof text === 'string' && PICKER_CLARIFICATION_HINT.test(text);
}

export function parseVideoSelectionReply(text) {
  if (typeof text !== 'string') return null;
  const match = text.trim().match(/^视频\s*([1-9]\d{0,18})$/);
  return match ? match[1] : null;
}

export function extractVideoPicker(snapshot) {
  if (!snapshot || snapshot.status !== 'NEEDS_INPUT') {
    return { active: false, candidates: [], allowBrowseAll: false };
  }
  const clarification = typeof snapshot.clarification === 'string' ? snapshot.clarification : '';
  const spec = snapshot.preparation?.specification;
  const lookupNeedsVideo =
    spec?.type === 'resource.lookup' && spec?.conditions?.selection_required === true;
  if (!isVideoPickerClarification(clarification) && !lookupNeedsVideo) {
    return { active: false, candidates: [], allowBrowseAll: false };
  }
  const candidates = [];
  for (const line of clarification.split(/\r?\n/)) {
    const match = line.match(CANDIDATE_LINE);
    if (!match) continue;
    candidates.push({
      index: Number(match[1]),
      title: match[2].trim(),
      videoId: match[3],
      publishedDate: (match[4] || '').trim(),
    });
    if (candidates.length >= 5) break;
  }
  return { active: true, candidates, allowBrowseAll: true };
}

export function myVideosPath({ query = '', offset = 0, limit = 10 } = {}) {
  const safeQuery = String(query ?? '').slice(0, 120);
  const safeOffset = Number.isSafeInteger(offset) && offset >= 0 && offset <= 1000 ? offset : 0;
  const safeLimit = Number.isSafeInteger(limit) && limit >= 1 && limit <= 20 ? limit : 10;
  const params = new URLSearchParams({
    query: safeQuery,
    offset: String(safeOffset),
    limit: String(safeLimit),
  });
  return `/api/agent/videos/mine?${params.toString()}`;
}
