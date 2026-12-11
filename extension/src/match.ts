// port of core/lib/src/match.dart

/** normalise, null if not a site */
export function normalizeSite(input: string): string | null {
  let s = input.trim();
  s = s.replace(/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//, '');
  s = s.replace(/^www\./i, '');
  s = s.replace(/#.*$/, '');
  while (s.endsWith('/')) s = s.slice(0, -1);
  if (!s || s.includes(' ')) return null;
  const slash = s.search(/[/?]/);
  const host = (slash === -1 ? s : s.slice(0, slash)).toLowerCase();
  if (!/^[a-z0-9-]+(\.[a-z0-9-]+)+(:\d+)?$/.test(host)) return null;
  return host + (slash === -1 ? '' : s.slice(slash));
}

/** not accounts */
const NOT_ACCOUNTS = new Set([
  'home', 'search', 'explore', 'i', 'settings', 'notifications', 'messages', 'hashtag', 'watch', 'shorts', 'results',
  'feed', 'p', 'reel', 'reels', 'stories', 'status', 'share', 'intent', 'login', 'about', 'help', 'tv', 'live',
]);

/** same as dart AccountRule.normalize */
export function normalizeAccount(input: string): string | null {
  const s = input.trim();
  if (!s || s.includes(' ')) return null;
  const handle = /^@([\p{L}\p{N}_.\-]{1,64})$/u.exec(s);
  if (handle) return '@' + handle[1];
  const short = /^\/?([uUrR])\/([A-Za-z0-9_\-]{2,32})$/.exec(s);
  if (short) return `reddit.com/${short[1].toLowerCase() === 'u' ? 'user' : 'r'}/${short[2]}`;
  const site = normalizeSite(s);
  if (!site) return null;
  const slash = site.search(/[/?]/);
  if (slash === -1) return null;
  let host = site.slice(0, slash).replace(/^(m|mobile|old|new)\./, '');
  if (host === 'twitter.com') host = 'x.com';
  const segs = site.slice(slash).split(/[/?#&=]/).filter((p) => p.length > 0);
  if (!segs.length) return null;
  const first = segs[0].toLowerCase();
  switch (host) {
    case 'youtube.com':
      if (first.startsWith('@')) return `${host}/${segs[0]}`;
      return ['channel', 'c', 'user'].includes(first) && segs.length > 1 ? `${host}/${first}/${segs[1]}` : null;
    case 'reddit.com':
      if ((first === 'u' || first === 'user') && segs.length > 1) return `${host}/user/${segs[1]}`;
      return first === 'r' && segs.length > 1 ? `${host}/r/${segs[1]}` : null;
    case 'tiktok.com':
      return first.startsWith('@') ? `${host}/${segs[0]}` : null;
    default:
      return NOT_ACCOUNTS.has(first) ? null : `${host}/${segs[0]}`;
  }
}

/** authors = whoever posted it */
export function accountAllowed(entries: readonly string[] | undefined, authors: readonly string[]): boolean {
  if (!entries?.length || !authors.length) return false;
  const keys = new Set(authors.map((a) => a.toLowerCase()));
  return entries.some((e) => keys.has(e.toLowerCase()));
}

export class SiteRule {
  private constructor(
    readonly text: string,
    readonly host: string,
    /** lowercase, "" = whole site */
    readonly path: string,
  ) {}

  static parse(input: string): SiteRule | null {
    const text = normalizeSite(input);
    if (text === null) return null;
    const slash = text.search(/[/?]/);
    const host = slash === -1 ? text : text.slice(0, slash);
    let path = slash === -1 ? '' : text.slice(slash).toLowerCase();
    if (path.startsWith('?')) path = '/' + path;
    return new SiteRule(text, host, path);
  }

  matches(url: string): boolean {
    let u: URL;
    try {
      u = new URL(url);
    } catch {
      return false;
    }
    if (!u.hostname) return false;
    const h = u.hostname.toLowerCase();
    const hostOnly = this.host.split(':')[0];
    if (h !== hostOnly && !h.endsWith('.' + hostOnly)) return false;
    if (!this.path) return true;
    let full = (u.pathname || '/').toLowerCase();
    if (u.search.length > 1) full += u.search.toLowerCase();
    // compare raw (no decoding), same as dart
    if (!full.startsWith(this.path)) return false;
    if (this.path.includes('?') || full.length === this.path.length) return true;
    return '/?#'.includes(full[this.path.length]);
  }

  /** RE2 for dnr, case insensitive */
  toRegex(): string {
    const esc = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const hostOnly = this.host.split(':')[0];
    const start = `^https?://([^/?#]*\\.)?${esc(hostOnly)}(:[0-9]+)?`;
    if (!this.path) return `${start}([/?#].*)?$`;
    if (this.path.includes('?')) return `${start}${esc(this.path)}.*$`;
    return `${start}${esc(this.path)}([/?#].*)?$`;
  }
}

/** same as dart patternFor */
export function keywordPattern(keyword: string): string {
  let k = keyword.trim().replace(/\u2019/g, "'");
  const anyEnding = k.endsWith('*');
  k = k.replace(/\*+$/, '');
  const parts = k
    .split(/[\s\-_]+/)
    .filter((p) => p.length > 0)
    .map((p) => p.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/'/g, "['\u2019]"));
  if (!anyEnding || !parts.length) {
    return '(?<![\\p{L}\\p{N}])' + parts.join('[\\s\\-_.]*') + "(?:['\u2019]s|s|es)?(?![\\p{L}\\p{N}])";
  }
  // hungarian a/e thing before endings
  parts[parts.length - 1] = parts[parts.length - 1].replace(/([aAeE])$/, (_, v: string) => `[${v}${'aA'.includes(v) ? 'á' : 'é'}]`);
  return '(?<![\\p{L}\\p{N}])' + parts.join('[\\s\\-_.]*') + '[\\p{L}\\p{N}]*';
}

export class KeywordMatcher {
  private entries: [string, RegExp][];
  /** combined pattern for a fast no-match */
  private all: RegExp | null;

  constructor(keywords: Iterable<string>) {
    const seen = new Set<string>();
    this.entries = [];
    for (const raw of keywords) {
      const k = raw.trim();
      if (!k.replace(/\*/g, '').trim() || seen.has(k)) continue;
      seen.add(k);
      this.entries.push([k, new RegExp(keywordPattern(k), 'iu')]);
    }
    this.all = this.entries.length ? new RegExp(this.entries.map(([, re]) => `(?:${re.source})`).join('|'), 'iu') : null;
  }

  get isEmpty(): boolean {
    return this.entries.length === 0;
  }

  find(text: string): string[] {
    if (!this.all?.test(text)) return [];
    return this.entries.filter(([, re]) => re.test(text)).map(([k]) => k);
  }

  any(text: string): boolean {
    return !!this.all?.test(text);
  }
}

/** same as dart BlockMatcher */
export class BlockMatcher {
  readonly keywords: KeywordMatcher;
  readonly spoilers: KeywordMatcher;
  readonly topics: KeywordMatcher;

  constructor(lists: { keywords?: string[]; spoilerWords?: string[]; topicWords?: string[] }) {
    this.keywords = new KeywordMatcher(lists.keywords ?? []);
    this.spoilers = new KeywordMatcher(lists.spoilerWords ?? []);
    this.topics = new KeywordMatcher(lists.topicWords ?? []);
  }

  get isEmpty(): boolean {
    return this.keywords.isEmpty && this.spoilers.isEmpty;
  }

  find(text: string): string[] {
    const k = this.keywords.find(text);
    const s = this.spoilers.find(text);
    if (!s.length) return k;
    if (!k.length && !this.topics.any(text)) return k;
    return [...k, ...s];
  }
}
