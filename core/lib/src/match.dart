/// matching, mirrored in extension/src/match.ts
library;

/// site rule
///
/// domain covers subdomains. path covers everything under it but not /r/GTA6memes.
/// rules with ? are prefix matches.
class SiteRule {
  const SiteRule._(this.text, this.host, this.path);

  final String text;
  final String host;

  /// lowercase, "" = whole site
  final String path;

  /// normalise input, null if not a site
  static String? normalize(String input) {
    var s = input.trim();
    s = s.replaceFirst(RegExp(r'^[a-zA-Z][a-zA-Z0-9+.-]*://'), '');
    s = s.replaceFirst(RegExp(r'^www\.', caseSensitive: false), '');
    s = s.replaceFirst(RegExp(r'#.*$'), '');
    while (s.endsWith('/')) {
      s = s.substring(0, s.length - 1);
    }
    if (s.isEmpty || s.contains(' ')) return null;
    final slash = s.indexOf(RegExp(r'[/?]'));
    final host = (slash == -1 ? s : s.substring(0, slash)).toLowerCase();
    if (!RegExp(r'^[a-z0-9-]+(\.[a-z0-9-]+)+(:\d+)?$').hasMatch(host)) return null;
    return host + (slash == -1 ? '' : s.substring(slash));
  }

  static SiteRule? parse(String input) {
    final text = normalize(input);
    if (text == null) return null;
    final slash = text.indexOf(RegExp(r'[/?]'));
    final host = slash == -1 ? text : text.substring(0, slash);
    var path = slash == -1 ? '' : text.substring(slash).toLowerCase();
    if (path.startsWith('?')) path = '/$path';
    return SiteRule._(text, host, path);
  }

  bool matchesUrl(String url) {
    final uri = Uri.tryParse(url);
    if (uri == null || uri.host.isEmpty) return false;
    return matchesUri(uri);
  }

  bool matchesUri(Uri uri) {
    final h = uri.host.toLowerCase();
    final hostOnly = host.split(':').first;
    if (h != hostOnly && !h.endsWith('.$hostOnly')) return false;
    if (path.isEmpty) return true;
    var full = (uri.path.isEmpty ? '/' : uri.path).toLowerCase();
    if (uri.hasQuery) full += '?${uri.query.toLowerCase()}';
    if (!full.startsWith(path)) return false;
    if (path.contains('?') || full.length == path.length) return true;
    return '/?#'.contains(full[path.length]);
  }
}

/// allow list entry, @name or a page like x.com/name
class AccountRule {
  const AccountRule._();

  /// not accounts
  static const _notAccounts = {
    'home', 'search', 'explore', 'i', 'settings', 'notifications', 'messages', 'hashtag', 'watch', 'shorts', 'results',
    'feed', 'p', 'reel', 'reels', 'stories', 'status', 'share', 'intent', 'login', 'about', 'help', 'tv', 'live',
  };

  /// cleaned up entry, null if not an account
  static String? normalize(String input) {
    final s = input.trim();
    if (s.isEmpty || s.contains(' ')) return null;
    final handle = RegExp(r'^@([\p{L}\p{N}_.\-]{1,64})$', unicode: true).firstMatch(s);
    if (handle != null) return '@${handle[1]}';
    final short = RegExp(r'^/?([uUrR])/([A-Za-z0-9_\-]{2,32})$').firstMatch(s);
    if (short != null) return 'reddit.com/${short[1]!.toLowerCase() == 'u' ? 'user' : 'r'}/${short[2]}';
    final site = SiteRule.normalize(s);
    if (site == null) return null;
    final slash = site.indexOf(RegExp(r'[/?]'));
    if (slash == -1) return null;
    var host = site.substring(0, slash).replaceFirst(RegExp(r'^(m|mobile|old|new)\.'), '');
    if (host == 'twitter.com') host = 'x.com';
    final segs = site.substring(slash).split(RegExp(r'[/?#&=]')).where((p) => p.isNotEmpty).toList();
    if (segs.isEmpty) return null;
    final first = segs[0].toLowerCase();
    switch (host) {
      case 'youtube.com':
        if (first.startsWith('@')) return '$host/${segs[0]}';
        return {'channel', 'c', 'user'}.contains(first) && segs.length > 1 ? '$host/$first/${segs[1]}' : null;
      case 'reddit.com':
        if ((first == 'u' || first == 'user') && segs.length > 1) return '$host/user/${segs[1]}';
        return first == 'r' && segs.length > 1 ? '$host/r/${segs[1]}' : null;
      case 'tiktok.com':
        return first.startsWith('@') ? '$host/${segs[0]}' : null;
      default:
        return _notAccounts.contains(first) ? null : '$host/${segs[0]}';
    }
  }

  /// [authors] = whoever posted it (x.com/name, @name)
  static bool allows(Iterable<String> entries, Iterable<String> authors) {
    final keys = {for (final a in authors) a.toLowerCase()};
    return entries.any((e) => keys.contains(e.toLowerCase()));
  }
}

/// keyword matching.
///
/// case insensitive, word start, plurals ok. spaces match - _ or nothing
/// * at the end = any ending
class KeywordMatcher {
  KeywordMatcher(Iterable<String> keywords)
      : _entries = [
          for (final k in keywords.map((k) => k.trim()).where((k) => k.replaceAll('*', '').trim().isNotEmpty).toSet())
            (k, RegExp(patternFor(k), caseSensitive: false, unicode: true)),
        ];

  final List<(String, RegExp)> _entries;

  bool get isEmpty => _entries.isEmpty;

  /// keep it js compatible
  static String patternFor(String keyword) {
    var k = keyword.trim().replaceAll('’', "'");
    final anyEnding = k.endsWith('*');
    k = k.replaceAll(RegExp(r'\*+$'), '');
    final parts = [
      for (final p in k.split(RegExp(r'[\s\-_]+')).where((p) => p.isNotEmpty)) RegExp.escape(p).replaceAll("'", "['’]"),
    ];
    if (!anyEnding || parts.isEmpty) {
      return r'(?<![\p{L}\p{N}])' + parts.join(r'[\s\-_.]*') + r"(?:['’]s|s|es)?(?![\p{L}\p{N}])";
    }
    // hungarian a/e thing before endings
    parts.last = parts.last.replaceFirstMapped(RegExp(r'([aAeE])$'), (m) => '[${m[1]}${'aA'.contains(m[1]!) ? 'á' : 'é'}]');
    return r'(?<![\p{L}\p{N}])' + parts.join(r'[\s\-_.]*') + r'[\p{L}\p{N}]*';
  }

  List<String> find(String text) => [
        for (final (k, re) in _entries)
          if (re.hasMatch(text)) k,
      ];

  bool any(String text) => _entries.any((e) => e.$2.hasMatch(text));
}

/// keywords always, spoiler words only with a topic word/keyword
class BlockMatcher {
  BlockMatcher({Iterable<String> keywords = const [], Iterable<String> spoilerWords = const [], Iterable<String> topicWords = const []})
      : keywords = KeywordMatcher(keywords),
        spoilers = KeywordMatcher(spoilerWords),
        topics = KeywordMatcher(topicWords);

  final KeywordMatcher keywords;
  final KeywordMatcher spoilers;
  final KeywordMatcher topics;

  bool get isEmpty => keywords.isEmpty && spoilers.isEmpty;

  List<String> find(String text) {
    final k = keywords.find(text);
    final s = spoilers.find(text);
    if (s.isEmpty) return k;
    if (k.isEmpty && !topics.any(text)) return k;
    return [...k, ...s];
  }
}
