package com.yang.controller.ime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * YANG 输入法引擎 7.1 — original native implementation.
 *
 * Architecture borrowed (not code) from studying rime/librime
 * (segmentor -> translator -> dictionary/user-dict), trime
 * and fcitx5-android: the input is first segmented into a
 * lattice of syllable / word / abbreviation / unfinished-tail
 * edges, then a k-best dynamic-programming pass over that
 * lattice produces whole-sentence candidates first, followed
 * by first-segment word candidates.
 *
 * The 6.2 root bug was whole-string dictionary matching:
 * after 2-3 syllables no key matched the full buffer, so
 * candidates vanished, and picking a candidate cleared the
 * whole buffer. Here every {@link Candidate} carries
 * {@code consumed} — how many input units (pinyin letters or
 * T9 digits) it accounts for — so picking a word only eats
 * its own segment and the remainder immediately re-segments
 * and keeps producing candidates. A long sentence therefore
 * never runs out of candidates: the best path always covers
 * the entire buffer (an unfinished final syllable and even a
 * raw-letter fallback edge guarantee a complete path).
 *
 * Pure Java, no Android dependencies, so it can be compiled
 * and unit-tested off-device.
 */
final class ImeEngine {

    private ImeEngine() {
    }

    /** One candidate: text plus how much input it consumes. */
    static final class Candidate {
        final String text;
        /** Pinyin letters (26-key) or digits (T9) consumed. */
        final int consumed;
        final double score;
        /** 本地纠错候选（近音/邻键/盲打），UI 小标记。 */
        final boolean corrected;
        /** 候选上方小字编码（7.3，与 iPhone 同效果）：
         *  拼音/T9 为切分拼写（ni'hao），五笔为全码，
         *  双拼为解码后的拼音。点小字按编码前缀筛选
         *  候选，再点取消；组字变化自动清筛选。 */
        final String code;

        Candidate(String text, int consumed, double score) {
            this(text, consumed, score, false, "");
        }

        Candidate(String text, int consumed, double score,
                  boolean corrected) {
            this(text, consumed, score, corrected, "");
        }

        Candidate(String text, int consumed, double score,
                  boolean corrected, String code) {
            this.text = text;
            this.consumed = consumed;
            this.score = score;
            this.corrected = corrected;
            this.code = code == null ? "" : code;
        }

        @Override
        public String toString() {
            return text + "(" + consumed + ")";
        }
    }

    /** User word-frequency learning (选词调频), backed by
     *  SharedPreferences in the service. */
    interface Learning {
        int count(String text);
    }

    private static final Learning NO_LEARNING = text -> 0;

    // ------------------------------------------------------------ indexes

    private static boolean built;
    private static final Set<String> SYLLABLES = new HashSet<>();
    private static final Map<String, Double> SYLLABLE_PRIOR =
            new HashMap<>();
    /** Proper prefix of a key -> keys having that prefix. */
    private static final Map<String, List<String>> PREFIX_KEYS =
            new HashMap<>();
    /** Word initials （简拼， e.g. "nh") -> word entries. */
    private static final Map<String, List<WordEntry>> INITIALS =
            new HashMap<>();
    /** T9 signature -> dictionary keys with that signature. */
    private static final Map<String, List<String>> SIG_KEYS =
            new HashMap<>();
    /** Proper prefix of a T9 signature -> keys. */
    private static final Map<String, List<String>> SIG_PREFIX_KEYS =
            new HashMap<>();
    /** T9 signature of word initials -> word entries. */
    private static final Map<String, List<WordEntry>>
            INITIALS_SIG = new HashMap<>();
    private static int maxKeyLen;
    private static final Map<String, Integer> KEY_ORDER =
            new HashMap<>();

    private static final class WordEntry {
        final String key;
        final String text;
        final int rank;
        final int order;

        WordEntry(String key, String text, int rank, int order) {
            this.key = key;
            this.text = text;
            this.rank = rank;
            this.order = order;
        }
    }

    /** Ultra-common syllables get a prior so e.g. T9 "64"
     *  ranks 你 (ni) above 米 (mi); dictionary order alone is
     *  alphabetical, not frequency. */
    private static final String PRIOR_SYLLABLES =
            "de le shi wo ni ta zai you he ren zhe zhong da "
            + "shang guo ge dao shuo yao qu lai kan hao mei "
            + "dou hui neng dui xiang qian hou li jiu ye hai "
            + "ba bei rang gei cong zi xiao duo shen me zen "
            + "na li jin tian ming wan zao dian mai dong xi "
            + "jia gong zuo xue sheng lao shi peng you ma "
            + "ba ba jie mei ge di nv hai zi qian shou ji "
            + "dian hua wei xin zhi fu bao kuai di ding dan "
            + "xian xie xin xing xue yan yang yao ye yi yin "
            + "ying yong yu yuan yue yun zao wan ye jian "
            + "jiao jie jin jing jiu ju jue jun kai kan kao "
            + "ke kong kou ku kuai kuan lai lan lang lao le "
            + "lei leng li lian liang liao lie lin ling liu "
            + "long lou lu lun luo ma mai man mang mao mei "
            + "men meng mi mian miao min ming mo mou mu na "
            + "nai nan nang nao nei nen neng nian niang "
            + "niao nin ning niu nong nuan nuo ou pa pai "
            + "pan pang pao pei pen peng pi pian piao pin "
            + "ping po pu qi qia qian qiang qiao qie qin "
            + "qing qiu qu quan que qun ran rang rao re ren "
            + "ri rong rou ru ruan rui run ruo sa sai san "
            + "sang sao se sen sha shai shan shang shao she "
            + "shen sheng shi shou shu shua shuai shuang "
            + "shui shun shuo si song sou su suan sui sun "
            + "suo tai tan tang tao te teng ti tian tiao "
            + "tie ting tong tou tu tuan tui tun tuo wa "
            + "wai wan wang wei wen weng wo wu xi xia xiang "
            + "xiao xu xuan xun ya yun za zai zan zang zao "
            + "ze zen zeng zha zhai zhan zhang zhao zhe zhen "
            + "zheng zhi zhong zhou zhu zhua zhuai zhuan "
            + "zhuang zhui zhun zhuo zi zong zou zu zuan "
            + "zui zun zuo";

    private static synchronized void build() {
        if (built) return;
        built = true;
        for (String s : ImeDictionary.SYLLABLES.split(" ")) {
            if (!s.isEmpty()) SYLLABLES.add(s);
        }
        String[] priors = PRIOR_SYLLABLES.split(" ");
        for (int i = 0; i < priors.length; i++) {
            SYLLABLE_PRIOR.putIfAbsent(priors[i],
                    Math.max(0.0, 1.2 - i * 0.012));
        }
        int order = 0;
        for (Map.Entry<String, String> entry
                : ImeDictionary.PINYIN.entrySet()) {
            String key = entry.getKey();
            KEY_ORDER.put(key, order);
            maxKeyLen = Math.max(maxKeyLen, key.length());
            for (int i = 1; i < key.length(); i++) {
                PREFIX_KEYS.computeIfAbsent(key.substring(0, i),
                        k -> new ArrayList<>()).add(key);
            }
            String sig = ImeDictionary.t9Signature(key);
            SIG_KEYS.computeIfAbsent(sig,
                    k -> new ArrayList<>()).add(key);
            for (int i = 1; i < sig.length(); i++) {
                SIG_PREFIX_KEYS.computeIfAbsent(sig.substring(0, i),
                        k -> new ArrayList<>()).add(key);
            }
            String[] texts = entry.getValue().split(" ");
            List<List<String>> segmentations = segmentations(key);
            if (!segmentations.isEmpty()
                    && segmentations.get(0).size() >= 2) {
                Set<String> seenInitials = new HashSet<>();
                for (List<String> seg : segmentations) {
                    StringBuilder initials = new StringBuilder();
                    for (String syllable : seg) {
                        initials.append(syllable.charAt(0));
                    }
                    if (!seenInitials.add(initials.toString())) {
                        continue;
                    }
                    for (int rank = 0; rank < texts.length; rank++) {
                        if (texts[rank].length() < 2) continue;
                        WordEntry word = new WordEntry(key,
                                texts[rank], rank, order);
                        INITIALS.computeIfAbsent(
                                initials.toString(),
                                k -> new ArrayList<>()).add(word);
                        INITIALS_SIG.computeIfAbsent(
                                ImeDictionary.t9Signature(
                                        initials.toString()),
                                k -> new ArrayList<>()).add(word);
                    }
                }
            }
            order++;
        }
        Comparator<String> byLenPriorOrder = (a, b) -> {
            if (a.length() != b.length()) {
                return a.length() - b.length();
            }
            double pa = SYLLABLE_PRIOR.getOrDefault(a, 0.0);
            double pb = SYLLABLE_PRIOR.getOrDefault(b, 0.0);
            if (pa != pb) return Double.compare(pb, pa);
            return KEY_ORDER.getOrDefault(a, 0)
                    - KEY_ORDER.getOrDefault(b, 0);
        };
        for (List<String> keys : PREFIX_KEYS.values()) {
            keys.sort(byLenPriorOrder);
        }
        for (List<String> keys : SIG_PREFIX_KEYS.values()) {
            keys.sort(byLenPriorOrder);
        }
        Comparator<WordEntry> byRankOrder = (a, b) -> {
            if (a.rank != b.rank) return a.rank - b.rank;
            return a.order - b.order;
        };
        for (List<WordEntry> words : INITIALS.values()) {
            words.sort(byRankOrder);
        }
        for (List<WordEntry> words : INITIALS_SIG.values()) {
            words.sort(byRankOrder);
        }
    }

    /** Syllable segmentations of a dictionary key, longest
     *  syllables first, keeping only minimum-count ones
     *  （方案 -> fang+an, not fan+gan; both are 2 syllables,
     *  longest-first ordering prefers fang). */
    private static List<List<String>> segmentations(String key) {
        List<List<String>> out = new ArrayList<>();
        segmentDfs(key, 0, new ArrayList<>(), out);
        if (out.isEmpty()) return out;
        int min = Integer.MAX_VALUE;
        for (List<String> seg : out) min = Math.min(min, seg.size());
        List<List<String>> kept = new ArrayList<>();
        for (List<String> seg : out) {
            if (seg.size() == min && kept.size() < 4) kept.add(seg);
        }
        return kept;
    }

    private static void segmentDfs(String key, int pos,
                                   List<String> current,
                                   List<List<String>> out) {
        if (out.size() >= 8) return;
        if (pos == key.length()) {
            out.add(new ArrayList<>(current));
            return;
        }
        for (int len = Math.min(6, key.length() - pos);
                len >= 1; len--) {
            String syllable = key.substring(pos, pos + len);
            if (SYLLABLES.contains(syllable)) {
                current.add(syllable);
                segmentDfs(key, pos + len, current, out);
                current.remove(current.size() - 1);
            }
        }
    }

    /** Composition display segment: wo'xiang, not woxiang. */
    private static String displayForKey(String key) {
        List<List<String>> segs = segmentations(key);
        if (segs.isEmpty()) return key;
        return String.join("'", segs.get(0));
    }

    private static String firstSyllable(String key) {
        List<List<String>> segs = segmentations(key);
        if (!segs.isEmpty() && !segs.get(0).isEmpty()) {
            return segs.get(0).get(0);
        }
        return key;
    }

    // ------------------------------------------------------------ lattice

    private static final class Edge {
        final String text;
        final int consumed;
        final double score;
        /** Full spelling of the segment (dict key / initials). */
        final String spelling;
        final String firstSyllable;
        /** Segment as shown in the composition display. */
        final String display;
        /** Candidate small-print code (segmented spelling). */
        final String code;

        Edge(String text, int consumed, double score,
             String spelling, String firstSyllable,
             String display, String code) {
            this.text = text;
            this.consumed = consumed;
            this.score = score;
            this.spelling = spelling;
            this.firstSyllable = firstSyllable;
            this.display = display;
            this.code = code == null ? "" : code;
        }
    }

    private static double freqBonus(int rank) {
        // 2.2 (not 3): rank-0 frequency must not nearly
        // cancel the -3.5 segment penalty, or fragmented
        // syllable chains （子+啊+你） beat one syllable （想）
        // in T9 signature collisions.
        return 2.2 / (1.0 + rank * 0.7);
    }

    private static double learnBonus(Learning learning,
                                     String text) {
        int count = learning == null ? 0 : learning.count(text);
        if (count <= 0) return 0;
        return Math.min(8.0, 2.0 * Math.log1p(count));
    }

    /**
     * Edge score, tuned so whole paths over the same input
     * compare sensibly: a per-segment penalty makes word
     * edges beat syllable-by-syllable （你好 > 你+好）, while
     * not rewarding raw character count （先 > 西+安 for
     * "xian"). Rank, syllable prior and user learning break
     * the remaining ties.
     */
    private static double edgeScore(String key, String text,
                                    int rank, double typeBonus,
                                    Learning learning) {
        double score = freqBonus(rank) - 3.5 + typeBonus;
        if (text.length() >= 2) {
            // Capped: a long 简拼 word （麻烦你了 via mfnl)
            // must not outscore exact segmentation.
            score += 1.5 + 0.8 * Math.min(2, text.length() - 1);
        }
        if (text.length() >= 2 && SYLLABLES.contains(key)) {
            // Word candidate merged into a syllable key
            // (xian -> 西安） is rare; 先 must stay first.
            score -= 1.0;
        }
        if (SYLLABLES.contains(key)) {
            score += SYLLABLE_PRIOR.getOrDefault(key, 0.0)
                    / (1.0 + rank);
        }
        // 生僻降权：词频序靠后逐档下沉，常用词优先。
        if (rank >= 5) score -= (rank - 4) * 0.14;
        if (rank >= 8) score -= (rank - 7) * 0.18;
        score += learnBonus(learning, text);
        return score;
    }

    private static void addDictEdges(List<Edge> edges, String key,
                                     int consumed, int rankCap,
                                     double typeBonus,
                                     String display,
                                     Learning learning) {
        String value = ImeDictionary.PINYIN.get(key);
        if (value == null) return;
        String[] texts = value.split(" ");
        String first = firstSyllable(key);
        for (int rank = 0; rank < Math.min(rankCap, texts.length);
                rank++) {
            edges.add(new Edge(texts[rank], consumed,
                    edgeScore(key, texts[rank], rank, typeBonus,
                            learning),
                    key, first, display, displayForKey(key)));
        }
    }

    private static List<Edge> pinyinEdges(String input, int pos,
                                          Learning learning) {
        List<Edge> edges = new ArrayList<>();
        int n = input.length();
        int maxLen = Math.min(maxKeyLen, n - pos);
        // Exact syllable / word keys.
        for (int len = 1; len <= maxLen; len++) {
            String key = input.substring(pos, pos + len);
            if (ImeDictionary.PINYIN.containsKey(key)) {
                boolean word = !SYLLABLES.contains(key);
                addDictEdges(edges, key, len, 24,
                        word ? 2.0 : 0.0, displayForKey(key),
                        learning);
            }
        }
        // 简拼： initials of a word (nh -> 你好）. Skipped
        // when the input is clearly full pinyin continuing
        // (ch + i in chifan must not offer 窗户 via "ch"),
        // and penalized so exact syllables/words win ties.
        for (int len = 2; len <= Math.min(6, n - pos); len++) {
            String initials = input.substring(pos, pos + len);
            if (pos + len < n
                    && "aeiouv".indexOf(input.charAt(pos + len)) >= 0
                    && PREFIX_KEYS.containsKey(initials)) {
                continue;
            }
            List<WordEntry> words = INITIALS.get(initials);
            if (words == null) continue;
            int added = 0;
            Set<String> seen = new HashSet<>();
            for (WordEntry word : words) {
                if (!seen.add(word.text)) continue;
                edges.add(new Edge(word.text, len,
                        edgeScore(word.key, word.text, word.rank,
                                -2.5, learning),
                        input.substring(pos, pos + len),
                        firstSyllable(word.key),
                        input.substring(pos, pos + len),
                        displayForKey(word.key)));
                if (++added >= 10) break;
            }
        }
        // Unfinished tail: the rest of the input is a proper
        // prefix of a longer key (niha -> 你好， n -> 你）.
        String rest = input.substring(pos);
        List<String> prefixed = PREFIX_KEYS.get(rest);
        if (prefixed != null) {
            int keys = 0;
            // If the rest already forms a complete syllable/
            // word, a longer speculative word is much less
            // likely (hao -> 好, not 好吃; niha -> 你好).
            double exactPenalty = ImeDictionary.PINYIN
                    .containsKey(rest) ? -4.2 : 0;
            for (String key : prefixed) {
                double penalty = -1.5 + exactPenalty
                        - 0.4 * (key.length() - rest.length());
                // 7.1 猜测词缺字越多越沉底：w 不出物业压我，
                // niha->你好（缺1字）不受影响。
                if (!SYLLABLES.contains(key)) {
                    penalty -= 0.9 * Math.max(0,
                            key.length() - rest.length() - 1);
                }
                addDictEdges(edges, key, rest.length(), 3,
                        SYLLABLES.contains(key) ? penalty
                                : penalty + 0.4,
                        rest, learning);
                if (++keys >= 8) break;
            }
        }
        // Raw fallback guarantees a complete path always.
        edges.add(new Edge(input.substring(pos, pos + 1), 1, -30,
                input.substring(pos, pos + 1),
                input.substring(pos, pos + 1),
                input.substring(pos, pos + 1),
                input.substring(pos, pos + 1)));
        return edges;
    }

    private static List<Edge> t9Edges(String digits, int pos,
                                      Learning learning) {
        List<Edge> edges = new ArrayList<>();
        int n = digits.length();
        int maxLen = Math.min(maxKeyLen, n - pos);
        // Exact T9 signature matches (64426 -> nihao 你好）.
        for (int len = 1; len <= maxLen; len++) {
            List<String> keys = SIG_KEYS.get(
                    digits.substring(pos, pos + len));
            if (keys == null) continue;
            for (String key : keys) {
                boolean word = !SYLLABLES.contains(key);
                // T9 word bonus is far lower than pinyin's:
                // digit signatures collide （像素 xiangsu vs
                // 想去 xiangqu share 9426478), so a colliding
                // word must not beat a common syllable chain.
                addDictEdges(edges, key, len, 12,
                        word ? -2.0 : 0.0, displayForKey(key),
                        learning);
            }
        }
        // 简拼 by digit signature of initials (94 -> zg 中国）.
        for (int len = 2; len <= Math.min(6, n - pos); len++) {
            List<WordEntry> words = INITIALS_SIG.get(
                    digits.substring(pos, pos + len));
            if (words == null) continue;
            int added = 0;
            Set<String> seen = new HashSet<>();
            for (WordEntry word : words) {
                if (!seen.add(word.text)) continue;
                edges.add(new Edge(word.text, len,
                        edgeScore(word.key, word.text, word.rank,
                                -3.0, learning),
                        word.key, firstSyllable(word.key),
                        displayForKey(word.key),
                        displayForKey(word.key)));
                if (++added >= 8) break;
            }
        }
        // Unfinished tail: remaining digits prefix a signature.
        String rest = digits.substring(pos);
        List<String> prefixed = SIG_PREFIX_KEYS.get(rest);
        if (prefixed != null) {
            int keys = 0;
            double exactPenalty = SIG_KEYS.containsKey(rest)
                    ? -4.2 : 0;
            for (String key : prefixed) {
                int sigLen = ImeDictionary.t9Signature(key)
                        .length();
                double penalty = -1.5 + exactPenalty
                        - 0.4 * (sigLen - rest.length());
                if (!SYLLABLES.contains(key)) {
                    penalty -= 0.9 * Math.max(0,
                            sigLen - rest.length() - 1);
                }
                addDictEdges(edges, key, rest.length(), 3,
                        SYLLABLES.contains(key) ? penalty
                                : penalty - 2.0,
                        displayForKey(key), learning);
                if (++keys >= 8) break;
            }
        }
        edges.add(new Edge(digits.substring(pos, pos + 1), 1, -30,
                digits.substring(pos, pos + 1),
                digits.substring(pos, pos + 1),
                digits.substring(pos, pos + 1),
                digits.substring(pos, pos + 1)));
        return edges;
    }

    // ------------------------------------------------------------ k-best DP

    private static final class Path {
        final String text;
        final double score;
        final int firstConsumed;
        final String firstSpelling;
        final String firstSyllable;
        final String display;
        final String code;

        Path(String text, double score, int firstConsumed,
             String firstSpelling, String firstSyllable,
             String display, String code) {
            this.text = text;
            this.score = score;
            this.firstConsumed = firstConsumed;
            this.firstSpelling = firstSpelling;
            this.firstSyllable = firstSyllable;
            this.display = display;
            this.code = code == null ? "" : code;
        }
    }

    private static List<Path> bestPaths(String input, boolean t9,
                                        Learning learning) {
        return bestPaths(input, t9, learning, "");
    }

    private static List<Path> bestPaths(String input, boolean t9,
                                        Learning learning,
                                        String firstFilter) {
        int n = input.length();
        @SuppressWarnings("unchecked")
        List<Path>[] dp = new List[n + 1];
        dp[n] = new ArrayList<>();
        dp[n].add(new Path("", 0, 0, "", "", "", ""));
        for (int pos = n - 1; pos >= 0; pos--) {
            List<Edge> edges = t9
                    ? t9Edges(input, pos, learning)
                    : pinyinEdges(input, pos, learning);
            List<Path> merged = new ArrayList<>();
            for (Edge edge : edges) {
                // T9 spelling filter applies inside the DP so
                // filtered sentence paths are not crowded out
                // of the unfiltered top-10.
                if (pos == 0 && firstFilter != null
                        && !firstFilter.isEmpty()
                        && !matchesFilter(edge.spelling,
                                edge.firstSyllable, firstFilter)) {
                    continue;
                }
                List<Path> tails = dp[pos + edge.consumed];
                if (tails == null) continue;
                int tailCap = Math.min(6, tails.size());
                for (int i = 0; i < tailCap; i++) {
                    Path tail = tails.get(i);
                    merged.add(new Path(edge.text + tail.text,
                            edge.score + tail.score,
                            edge.consumed, edge.spelling,
                            edge.firstSyllable,
                            tail.display.isEmpty()
                                    ? edge.display
                                    : edge.display + "'"
                                            + tail.display,
                            tail.code.isEmpty()
                                    ? edge.code
                                    : edge.code + "'"
                                            + tail.code));
                }
            }
            merged.sort((a, b) -> Double.compare(b.score, a.score));
            List<Path> kept = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Path path : merged) {
                if (!seen.add(path.text)) continue;
                kept.add(path);
                if (kept.size() >= 10) break;
            }
            dp[pos] = kept;
        }
        return dp[0] == null ? new ArrayList<>() : dp[0];
    }

    private static List<Candidate> assemble(String input,
                                            boolean t9,
                                            String filter,
                                            Learning learning) {
        build();
        List<Candidate> out = new ArrayList<>();
        if (input == null || input.isEmpty()) return out;
        if (learning == null) learning = NO_LEARNING;
        List<Edge> firstEdges = t9
                ? t9Edges(input, 0, learning)
                : pinyinEdges(input, 0, learning);
        // Segment alternatives: longer consumption first
        // among near-equal scores （买 over 简拼 那个 in T9).
        firstEdges.sort((a, b) -> Double.compare(
                b.score + 0.3 * b.consumed,
                a.score + 0.3 * a.consumed));

        boolean useFilter = filter != null && !filter.isEmpty();
        if (useFilter) {
            boolean any = false;
            for (Edge edge : firstEdges) {
                if (matchesFilter(edge.spelling,
                        edge.firstSyllable, filter)) {
                    any = true;
                    break;
                }
            }
            // A stale filter must never leave zero candidates.
            useFilter = any;
        }
        List<Path> paths = bestPaths(input, t9, learning,
                useFilter ? filter : "");

        Map<String, Candidate> byText = new LinkedHashMap<>();
        // 1) Whole-sentence best paths first (space picks #1).
        int sentenceCap = input.length() <= 2 ? 10
                : input.length() == 3 ? 6 : 4;
        int sentences = 0;
        for (Path path : paths) {
            if (useFilter && !matchesFilter(path.firstSpelling,
                    path.firstSyllable, filter)) {
                continue;
            }
            if (byText.putIfAbsent(path.text, new Candidate(
                    path.text, input.length(), path.score,
                    false, path.code)) == null) {
                sentences++;
            }
            if (sentences >= sentenceCap) break;
        }
        // 2) First-segment words: picking one consumes only
        //    its segment, the rest keeps composing.
        int segments = 0;
        for (Edge edge : firstEdges) {
            if (edge.score <= -30) continue; // raw fallback
            if (useFilter && !matchesFilter(edge.spelling,
                    edge.firstSyllable, filter)) {
                continue;
            }
            if (byText.putIfAbsent(edge.text, new Candidate(
                    edge.text, edge.consumed, edge.score,
                    false, edge.code)) == null) {
                segments++;
            }
            if (segments >= 28) break;
        }
        out.addAll(byText.values());
        if (out.isEmpty()) {
            out.add(new Candidate(input, input.length(), -30,
                    false, input));
        }
        return dedup(out);
    }

    private static boolean matchesFilter(String spelling,
                                         String firstSyllable,
                                         String filter) {
        return filter.equals(spelling)
                || filter.equals(firstSyllable);
    }


    /** 7.1 彻底去重：同字多路径（整句/分段/简拼/纠正/
     *  联想）只保留最靠前一条，顺序不变。 */
    static List<Candidate> dedup(List<Candidate> in) {
        List<Candidate> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Candidate c : in) {
            if (c == null || c.text == null || c.text.isEmpty()) {
                continue;
            }
            if (seen.add(c.text)) out.add(c);
        }
        return out;
    }

    /** 短输入常用直达：65/ok -> OK 置顶（整段消费）。 */
    private static List<Candidate> withShortCommon(
            String input, boolean t9, List<Candidate> base) {
        String hit = null;
        if (t9 && "65".equals(input)) hit = "OK";
        if (!t9 && "ok".equals(input)) hit = "OK";
        if (hit == null) return dedup(base);
        List<Candidate> out = new ArrayList<>();
        out.add(new Candidate(hit, input.length(), 99, false, input));
        out.addAll(base);
        return dedup(out);
    }

    // ------------------------------------------------------------ public API

    static List<Candidate> pinyinCandidates(String input,
                                            Learning learning) {
        List<Candidate> base = assemble(input, false, "",
                learning);
        if (input == null || input.length() < 3
                || input.length() > 18) {
            return withShortCommon(input, false, base);
        }
        build();
        Set<String> existing = new HashSet<>();
        for (Candidate c : base) existing.add(c.text);
        double baseTop = base.isEmpty() ? -30
                : base.get(0).score;
        List<Candidate> corrected = new ArrayList<>();
        for (String variant : ImeAi.pinyinVariants(input)) {
            if (corrected.size() >= 3) break;
            boolean dictWord = ImeDictionary.PINYIN
                    .containsKey(variant)
                    && !SYLLABLES.contains(variant);
            if (!dictWord && segmentations(variant).isEmpty()) {
                continue;
            }
            List<Candidate> vc = assemble(variant, false, "",
                    learning);
            if (vc.isEmpty()) continue;
            Candidate top = vc.get(0);
            // 纠正结果必须全汉字（无 raw 字母残留）
            boolean clean = true;
            for (int i = 0; i < top.text.length(); i++) {
                char ch = top.text.charAt(i);
                if (ch >= 'a' && ch <= 'z') clean = false;
            }
            if (!clean) continue;
            if (existing.contains(top.text)) continue;
            boolean dupCorrected = false;
            for (Candidate c : corrected) {
                if (c.text.equals(top.text)) dupCorrected = true;
            }
            if (dupCorrected) continue;
            double score = top.score - 2.5
                    + (dictWord ? 1.5 : 0);
            // 质量门槛 7.1：原输入本身成立（整句全汉字）时，
            // 纠正必须明显优于原路径才出现，正常输入不被
            // 你要/收据/雾霾类邻键候选污染；原路径含残留
            // 字母（真打错）时放宽。zongguo->中国仍置顶。
            boolean baseClean = !base.isEmpty();
            if (baseClean) {
                for (int i = 0; i < base.get(0).text.length(); i++) {
                    char ch = base.get(0).text.charAt(i);
                    if (ch >= 'a' && ch <= 'z'
                            || ch >= '0' && ch <= '9') {
                        baseClean = false;
                    }
                }
            }
            if (baseClean && score < baseTop + 1.0) continue;
            if (!baseClean && score < baseTop - 4) continue;
            existing.add(top.text);
            corrected.add(new Candidate(top.text,
                    input.length(), score, true, top.code));
        }
        if (corrected.isEmpty()) return dedup(base);
        corrected.sort((a, b) -> Double.compare(b.score,
                a.score));
        ImeAi.diagCorrections += corrected.size();
        // 纠正版整段消费，同名分段候选去掉防重复。
        Set<String> correctedTexts = new HashSet<>();
        for (Candidate c : corrected) correctedTexts.add(c.text);
        List<Candidate> filteredBase = new ArrayList<>();
        for (Candidate c : base) {
            if (!correctedTexts.contains(c.text)) {
                filteredBase.add(c);
            }
        }
        base = filteredBase;
        List<Candidate> out = new ArrayList<>();
        if (corrected.get(0).score > baseTop) {
            // 原输入明显打错（zongguo/盲打）：纠正置顶。
            out.addAll(corrected);
            out.addAll(base);
        } else {
            // 原输入本身成立：纠正排在常用候选之后。
            int head = Math.min(3, base.size());
            out.addAll(base.subList(0, head));
            out.addAll(corrected);
            out.addAll(base.subList(head, base.size()));
        }
        return dedup(out);
    }

    static List<Candidate> t9Candidates(String digits,
                                        String filter,
                                        Learning learning) {
        return withShortCommon(digits, true,
                assemble(digits, true, filter, learning));
    }

    /** Segmented composition display, e.g. wo'xiang'qu or
     *  (T9) ni'hao, from the best path. */
    static String segmentDisplay(String input, boolean t9,
                                 Learning learning) {
        return segmentDisplay(input, t9, learning, "");
    }

    static String segmentDisplay(String input, boolean t9,
                                 Learning learning,
                                 String filter) {
        build();
        if (input == null || input.isEmpty()) return "";
        List<Path> paths = bestPaths(input, t9,
                learning == null ? NO_LEARNING : learning,
                filter == null ? "" : filter);
        if (!paths.isEmpty() && !paths.get(0).display.isEmpty()) {
            return paths.get(0).display;
        }
        return input;
    }

    /** T9 spelling filter chips: exact spellings for the
     *  whole digit string first, then first-syllable
     *  spellings whose signature prefixes the digits. */
    static List<String> t9Spellings(String digits) {
        build();
        List<String> out = new ArrayList<>();
        if (digits == null || digits.isEmpty()) return out;
        Set<String> seen = new HashSet<>();
        List<String> exact = SIG_KEYS.get(digits);
        if (exact != null) {
            List<String> sorted = new ArrayList<>(exact);
            sorted.sort((a, b) -> {
                boolean aw = !SYLLABLES.contains(a);
                boolean bw = !SYLLABLES.contains(b);
                if (aw != bw) return aw ? -1 : 1;
                return Double.compare(
                        SYLLABLE_PRIOR.getOrDefault(b, 0.0),
                        SYLLABLE_PRIOR.getOrDefault(a, 0.0));
            });
            for (String key : sorted) {
                if (seen.add(key)) out.add(key);
                if (out.size() >= 4) break;
            }
        }
        List<String> firstSyllables = new ArrayList<>();
        for (String syllable : SYLLABLES) {
            String sig = ImeDictionary.t9Signature(syllable);
            if (sig.length() >= 2 && sig.length() < digits.length()
                    && digits.startsWith(sig)) {
                firstSyllables.add(syllable);
            }
        }
        firstSyllables.sort((a, b) -> {
            if (a.length() != b.length()) {
                return b.length() - a.length();
            }
            return Double.compare(
                    SYLLABLE_PRIOR.getOrDefault(b, 0.0),
                    SYLLABLE_PRIOR.getOrDefault(a, 0.0));
        });
        for (String syllable : firstSyllables) {
            if (seen.add(syllable)) out.add(syllable);
            if (out.size() >= 10) break;
        }
        return out;
    }

    // ------------------------------------------------------------ wubi / shuangpin (7.2)

    /** 五笔常用字词码表（86版：一级简码+高频字词）。
     *  格式 code=字词，空格分隔；候选按精确码优先、
     *  码长、表内顺序排。词表外编码回退显示编码本身，
     *  永远不卡死。 */
    private static final String WUBI_TABLE =
            "g=一 f=地 d=在 s=要 a=工 h=上 j=是 k=中 l=国 m=同 "
            + "t=和 r=的 e=有 w=人 q=我 y=主 u=产 i=不 o=为 p=这 n=民 b=了 v=发 c=以 x=经 "
            + "wq=你 wu=们 yp=这 wh=个 hh=上 kh=中 lg=国 wb=他 vbn=她 "
            + "gc=到 jf=时 dd=大 fb=地 yl=为 bb=子 yu=说 tg=生 rh=年 "
            + "ud=着 yi=就 tk=和 sv=要 bm=出 bn=也 tj=得 rg=后 th=自 "
            + "ny=以 wf=会 pe=家 sk=可 gh=下 dm=而 fp=过 gd=天 fc=去 "
            + "ce=能 cf=对 ih=小 qq=多 qd=然 gf=于 ip=学 tc=么 pp=之 "
            + "ft=都 vb=好 rhf=看 fh=起 iv=当 im=没 dn=成 kw=只 vk=如 "
            + "gk=事 rc=把 gi=还 et=用 tx=第 su=样 ut=道 sh=想 wt=作 "
            + "ga=开 ug=美 uk=总 ww=从 fq=无 ng=情 nn=己 jb=最 vv=女 "
            + "wj=但 gm=现 ue=前 hx=些 rn=所 mg=同 jj=日 rt=手 tf=行 "
            + "uj=意 fcq=动 yy=方 dw=期 px=它 udh=头 xc=经 ta=长 qt=儿 "
            + "lk=回 wug=位 wv=分 ep=爱 ftx=老 ld=因 tv=很 xw=给 qk=名 "
            + "if=法 ujt=间 ad=斯 td=知 an=世 wfh=什 gma=两 uq=次 wgk=使 "
            + "tm=身 ftj=者 pu=被 ym=高 pl=军 fj=进 yt=话 iph=常 gn=与 "
            + "ghd=正 tkf=各 ts=条 gu=平 ov=数 yh=让 rb=报 gj=更 by=孩 "
            + "dnv=万 je=明 gae=形 shg=相 hk=点 us=新 kr=听 fci=却 whn=候 "
            + "ytf=许 yw=认 fhv=真 tfq=先 kn=呢 rr=白 kc=吧 "
            + "khlg=中国 trwu=我们 wqvb=你好 ytyt=谢谢 rtsm=手机 jney=电脑 "
            + "apiq=荣耀 wwst=价格 wdgj=优惠 itfc=活动 wygd=今天 jegd=明天 "
            + "jtgd=昨天 jfuj=时间 aawt=工作 ipnu=学习 tgit=生活 eedc=朋友 "
            + "pew=家人 wcng=公司 ptyn=客户 ukkk=产品 rfjg=质量 tetl=服务 "
            + "ukjg=问题 skny=可以 imde=没有 tdut=知道 fkcq=喜欢 fssv=需要 "
            + "yiyy=应该 nnxc=已经 gmdh=现在 whjf=时候 ldyl=因为 rnny=所以 "
            + "wjjg=但是 vkjs=如果 degi=还有 ypwh=这个 vwwh=那个 wftc=什么 "
            + "thtc=怎么 ywtc=为什么 qiqg=多少钱 wgpe=便宜 khtg=贵重 qkxj=免费 "
            + "fcwf=支付 tmwy=微信 jnyt=电话 kgdc=号码 fbfh=地址 qkpb=名字 "
            + "tvvb=很好 givb=不好 gmmq=再见 jhh=早上 jqh=晚上 khtf=中午 "
            + "ghtf=下午 hhtf=上午 "
            + "wyjj=今日 jejj=明日 "
            + "ipb=学 nu=习 sm=机 jn=电 ey=脑 ap=荣 iq=耀 wwj=价 st=格 "
            + "wdn=优 gjh=惠 fcl=动 wyn=今 jt=昨 "
            + "aa=工 wt=作 tg=生 itd=活 ee=朋 dc=友 wc=公 ng=司 pt=客 "
            + "yn=户 kk=品 rf=质 jg=量 te=服 tl=务 uk=问 jg=题";
    private static List<String[]> wubiEntries;

    static List<Candidate> wubiCandidates(String input,
                                          Learning learning) {
        List<Candidate> out = new ArrayList<>();
        if (input == null || input.isEmpty()) return out;
        if (wubiEntries == null) {
            wubiEntries = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String token : WUBI_TABLE.split(" ")) {
                int eq = token.indexOf('=');
                if (eq <= 0) continue;
                String code = token.substring(0, eq);
                String text = token.substring(eq + 1);
                if (seen.add(code + "|" + text)) {
                    wubiEntries.add(new String[]{code, text});
                }
            }
        }
        List<String[]> hits = new ArrayList<>();
        for (String[] e : wubiEntries) {
            if (e[0].startsWith(input)) hits.add(e);
        }
        hits.sort((a, b) -> {
            boolean ae = a[0].equals(input);
            boolean be = b[0].equals(input);
            if (ae != be) return ae ? -1 : 1;
            if (a[0].length() != b[0].length()) {
                return a[0].length() - b[0].length();
            }
            int la = learning == null ? 0
                    : learning.count(a[1]);
            int lb = learning == null ? 0
                    : learning.count(b[1]);
            return Integer.compare(lb, la);
        });
        Set<String> seenText = new HashSet<>();
        for (String[] e : hits) {
            if (seenText.add(e[1])) {
                out.add(new Candidate(e[1], input.length(),
                        10 - e[0].length(), false, e[0]));
            }
            if (out.size() >= 24) break;
        }
        if (out.isEmpty()) {
            out.add(new Candidate(input, input.length(), 0,
                    false, input));
        }
        return out;
    }

    /** 小鹤双拼：声母 v=zh i=ch u=sh，其余同键；
     *  韵母键位见表。两键一音节，解码成全拼后走
     *  现有拼音引擎（含整句/纠错），选词吃掉全部编码。 */
    private static final Map<Character, String[]> SP_FINALS =
            new HashMap<>();
    static {
        SP_FINALS.put('q', new String[]{"iu"});
        SP_FINALS.put('w', new String[]{"ei"});
        SP_FINALS.put('e', new String[]{"e"});
        SP_FINALS.put('r', new String[]{"uan"});
        SP_FINALS.put('t', new String[]{"ue"});
        SP_FINALS.put('y', new String[]{"un"});
        SP_FINALS.put('u', new String[]{"u"});
        SP_FINALS.put('i', new String[]{"i"});
        SP_FINALS.put('o', new String[]{"uo", "o"});
        SP_FINALS.put('p', new String[]{"ie"});
        SP_FINALS.put('a', new String[]{"a"});
        SP_FINALS.put('s', new String[]{"ong", "iong"});
        SP_FINALS.put('d', new String[]{"ai"});
        SP_FINALS.put('f', new String[]{"en"});
        SP_FINALS.put('g', new String[]{"eng"});
        SP_FINALS.put('h', new String[]{"ang"});
        SP_FINALS.put('j', new String[]{"an"});
        SP_FINALS.put('k', new String[]{"ing", "uai"});
        SP_FINALS.put('l', new String[]{"iang", "uang"});
        SP_FINALS.put('z', new String[]{"ou"});
        SP_FINALS.put('x', new String[]{"ia", "ua"});
        SP_FINALS.put('c', new String[]{"ao"});
        SP_FINALS.put('v', new String[]{"ui"});
        SP_FINALS.put('b', new String[]{"in"});
        SP_FINALS.put('n', new String[]{"iao"});
        SP_FINALS.put('m', new String[]{"ian"});
    }

    private static String spInitial(char c) {
        switch (c) {
            case 'v': return "zh";
            case 'i': return "ch";
            case 'u': return "sh";
            default: return String.valueOf(c);
        }
    }

    /** 解码双拼编码为全拼串（多义韵母取首选，用于显示）。 */
    static String shuangpinDisplay(String input) {
        if (input == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i + 1 < input.length(); i += 2) {
            List<String> syllables = spSyllables(
                    input.charAt(i), input.charAt(i + 1));
            if (out.length() > 0) out.append('\'');
            out.append(syllables.isEmpty()
                    ? input.substring(i, i + 2)
                    : syllables.get(0));
        }
        if (input.length() % 2 == 1) {
            if (out.length() > 0) out.append('\'');
            out.append(input.charAt(input.length() - 1));
        }
        return out.toString();
    }

    private static List<String> spSyllables(char a, char b) {
        List<String> out = new ArrayList<>();
        String pair = "" + a + b;
        // 零声母：ai/ei/ao/ou/an/en/ang/eng/er 直打，
        // a/o/e 双打。
        if ("ai ei ao ou an en er".contains(pair)
                || pair.equals("aa") || pair.equals("oo")
                || pair.equals("ee")) {
            out.add(pair.equals("aa") ? "a"
                    : pair.equals("oo") ? "o"
                    : pair.equals("ee") ? "e" : pair);
            return out;
        }
        String[] finals = SP_FINALS.get(b);
        if (finals == null) return out;
        String initial = spInitial(a);
        for (String fin : finals) {
            String syllable = initial + fin;
            // j/q/x/y + u 系韵母写 u（ju/qu/xu/yu、jue 等）
            syllable = syllable.replace("jv", "ju")
                    .replace("qv", "qu").replace("xv", "xu")
                    .replace("yv", "yu");
            // 只留合法音节：sh+iang 这类组合不存在，
            // 留着会让引擎切成 shi+ang 污染候选。
            if ((" " + ImeDictionary.SYLLABLES + " ")
                    .contains(" " + syllable + " ")) {
                out.add(syllable);
            }
        }
        return out;
    }

    static List<Candidate> shuangpinCandidates(
            String input, Learning learning) {
        List<Candidate> out = new ArrayList<>();
        if (input == null || input.length() < 2) return out;
        int pairs = input.length() / 2;
        List<List<String>> perPair = new ArrayList<>();
        for (int i = 0; i < pairs; i++) {
            List<String> syllables = spSyllables(
                    input.charAt(i * 2),
                    input.charAt(i * 2 + 1));
            if (syllables.isEmpty()) return out;
            perPair.add(syllables);
        }
        // 多义韵母组合（每对至多 2 义，组合上限 16）
        List<String> combos = new ArrayList<>();
        combos.add("");
        for (List<String> syllables : perPair) {
            List<String> next = new ArrayList<>();
            for (String base : combos) {
                for (String syllable : syllables) {
                    next.add(base + syllable);
                }
            }
            combos = next;
            if (combos.size() > 16) {
                combos = combos.subList(0, 16);
            }
        }
        // 多义韵母各组合候选按分数合并排序，
        // 不能让首个组合（如 l=iang）压过正确组合
        // （l=uang 的双拼）。
        List<Candidate> merged = new ArrayList<>();
        for (String pinyin : combos) {
            for (Candidate c : pinyinCandidates(pinyin,
                    learning)) {
                merged.add(new Candidate(c.text,
                        input.length(), c.score,
                        c.corrected, c.code));
            }
        }
        merged.sort((a, b) -> Double.compare(
                b.score, a.score));
        Set<String> seen = new HashSet<>();
        for (Candidate c : merged) {
            if (seen.add(c.text)) out.add(c);
            if (out.size() >= 24) break;
        }
        return out;
    }
}
