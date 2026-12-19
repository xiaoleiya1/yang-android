package com.yang.controller.ime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本地智能层 7.1 — 纯本地规则/词频模型，无网络、不冒充云 AI。
 * 拼音近音混淆、QWERTY 邻键盲打、英文拼写纠错、上下文
 * bigram 联想、语音文本自动修正（去口头禅/同音搭配/
 * 自动标点/金额格式化/重复去重）。纯 Java，可离线自测。
 */
final class ImeAi {

    private ImeAi() {
    }

    // 诊断计数（服务层一键复制，不静默失败）
    static int diagCorrections;
    static int diagVoicePartials;
    static int diagVoiceFixes;
    static int diagPanelFlips;
    static int diagAssociations;

    static String diagnostics() {
        return "YANG输入法7.6诊断 纠错候选=" + diagCorrections
                + " 语音partial=" + diagVoicePartials
                + " 语音修正=" + diagVoiceFixes
                + " 面板翻页=" + diagPanelFlips
                + " 联想上屏=" + diagAssociations;
    }

    // ------------------------------------------------ 拼音变体生成

    private static final String[] ROWS = {
            "qwertyuiop", "asdfghjkl", "zxcvbnm"};

    private static List<Character> neighbors(char c) {
        List<Character> out = new ArrayList<>();
        for (int r = 0; r < ROWS.length; r++) {
            int i = ROWS[r].indexOf(c);
            if (i < 0) continue;
            for (int dr = -1; dr <= 1; dr++) {
                int rr = r + dr;
                if (rr < 0 || rr >= ROWS.length) continue;
                for (int di = -1; di <= 1; di++) {
                    int ii = i + di;
                    if (ii < 0 || ii >= ROWS[rr].length()) continue;
                    char n = ROWS[rr].charAt(ii);
                    if (n != c && !out.contains(n)) out.add(n);
                }
            }
        }
        return out;
    }

    /** 近音混淆替换表：zh/z ch/c sh/s n/l r/l f/h 前后鼻音。 */
    private static final String[][] FUZZY = {
            {"zh", "z"}, {"z", "zh"}, {"ch", "c"}, {"c", "ch"},
            {"sh", "s"}, {"s", "sh"},
            {"ang", "an"}, {"an", "ang"}, {"eng", "en"},
            {"en", "eng"}, {"ing", "in"}, {"in", "ing"},
            {"iang", "ian"}, {"ian", "iang"},
            {"uang", "uan"}, {"uan", "uang"},
    };

    /**
     * 一次编辑内的纠正变体：近音混淆、声母 n/l、r/l、f/h、
     * 邻键误触、重复字母删除、漏字母（删一位反推由词典
     * 前缀覆盖，这里补相邻换位）。上限防爆。
     */
    static List<String> pinyinVariants(String input) {
        return pinyinVariants(input, true);
    }

    /** fuzzy=false 时只做邻键/换位/重复纠错，不做
     *  平翘舌/前后鼻音/声母混淆（模糊拼音开关）。 */
    static List<String> pinyinVariants(String input,
                                       boolean fuzzy) {
        Set<String> out = new LinkedHashSet<>();
        if (input == null || input.length() < 2) return new ArrayList<>(out);
        // 近音混淆（每个出现位置各生成一个）
        for (String[] pair : fuzzy ? FUZZY : new String[0][]) {
            int from = 0;
            while (true) {
                int idx = input.indexOf(pair[0], from);
                if (idx < 0) break;
                // an->ang 不能吃掉 ang 的 an（已由 ang->an 覆盖）
                if (pair[0].equals("an") && input.startsWith("ang", idx)) {
                    from = idx + 1;
                    continue;
                }
                if (pair[0].equals("en") && input.startsWith("eng", idx)) {
                    from = idx + 1;
                    continue;
                }
                if (pair[0].equals("in") && input.startsWith("ing", idx)) {
                    from = idx + 1;
                    continue;
                }
                // z->zh 不能在已有 zh 上叠加
                if (pair[0].equals("z") && input.startsWith("zh", idx)) {
                    from = idx + 1;
                    continue;
                }
                if (pair[0].equals("c") && input.startsWith("ch", idx)) {
                    from = idx + 1;
                    continue;
                }
                if (pair[0].equals("s") && input.startsWith("sh", idx)) {
                    from = idx + 1;
                    continue;
                }
                out.add(input.substring(0, idx) + pair[1]
                        + input.substring(idx + pair[0].length()));
                from = idx + 1;
            }
        }
        // 声母混淆：音节首 n<->l, r->l, f<->h（词首与元音后）
        for (int i = 0; fuzzy && i < input.length(); i++) {
            char c = input.charAt(i);
            boolean initial = i == 0
                    || "aeiouv".indexOf(input.charAt(i - 1)) >= 0;
            if (!initial) continue;
            char swap = 0;
            if (c == 'n') swap = 'l';
            else if (c == 'l') swap = 'n';
            else if (c == 'r') swap = 'l';
            else if (c == 'f') swap = 'h';
            // 7.1 修崩溃：i==0 时不能读 charAt(i-1)
            // （hao/huijia 曾直接抛异常、候选消失）。
            else if (c == 'h' && !(i > 0
                    && "zcs".indexOf(input.charAt(i - 1)) >= 0)) {
                swap = 'f';
            }
            if (swap != 0) {
                out.add(input.substring(0, i) + swap
                        + input.substring(i + 1));
            }
        }
        // 重复字母删除（nihaoo -> nihao）
        for (int i = 1; i < input.length(); i++) {
            if (input.charAt(i) == input.charAt(i - 1)) {
                out.add(input.substring(0, i)
                        + input.substring(i + 1));
            }
        }
        // 相邻换位（nih ao 打反）
        for (int i = 0; i + 1 < input.length(); i++) {
            if (input.charAt(i) != input.charAt(i + 1)) {
                out.add(input.substring(0, i)
                        + input.charAt(i + 1) + input.charAt(i)
                        + input.substring(i + 2));
            }
        }
        // 邻键误触（盲打）：每位换邻键
        if (input.length() <= 18) {
            for (int i = 0; i < input.length(); i++) {
                for (char n : neighbors(input.charAt(i))) {
                    out.add(input.substring(0, i) + n
                            + input.substring(i + 1));
                    if (out.size() >= 220) break;
                }
                if (out.size() >= 220) break;
            }
        }
        out.remove(input);
        return new ArrayList<>(out);
    }

    // ------------------------------------------------ 英文纠错

    static int editDistance(String a, String b) {
        int[][] dp = new int[a.length() + 1][b.length() + 1];
        for (int i = 0; i <= a.length(); i++) dp[i][0] = i;
        for (int j = 0; j <= b.length(); j++) dp[0][j] = j;
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                dp[i][j] = Math.min(
                        Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                        dp[i - 1][j - 1] + cost);
                // 相邻换位 te h -> the
                if (i > 1 && j > 1
                        && a.charAt(i - 1) == b.charAt(j - 2)
                        && a.charAt(i - 2) == b.charAt(j - 1)) {
                    dp[i][j] = Math.min(dp[i][j], dp[i - 2][j - 2] + 1);
                }
            }
        }
        return dp[a.length()][b.length()];
    }

    /** 英文拼写纠正：编辑距离 + 邻键，常用词表优先。 */
    static List<String> englishCorrections(String word) {
        List<String> out = new ArrayList<>();
        if (word == null || word.length() < 3) return out;
        String lower = word.toLowerCase(java.util.Locale.ROOT);
        int maxDist = lower.length() <= 4 ? 1 : 2;
        List<String[]> scored = new ArrayList<>();
        for (int i = 0; i < ImeDictionary.EN_WORDS.length; i++) {
            String cand = ImeDictionary.EN_WORDS[i];
            if (cand.equals(lower)
                    || Math.abs(cand.length() - lower.length()) > maxDist) {
                continue;
            }
            int d = editDistance(lower, cand);
            if (d <= maxDist) {
                scored.add(new String[]{cand,
                        String.valueOf(d * 1000 + i)});
            }
        }
        scored.sort((a, b) -> Integer.compare(
                Integer.parseInt(a[1]), Integer.parseInt(b[1])));
        for (String[] s : scored) {
            if (out.contains(s[0])) continue;
            out.add(s[0]);
            if (out.size() >= 5) break;
        }
        return out;
    }

    // ------------------------------------------------ 上下文联想 bigram

    private static final Map<String, String[]> BIGRAM =
            new LinkedHashMap<>();

    static {
        BIGRAM.put("我", new String[]{"想", "是", "要", "去", "的", "在", "觉得", "看一下"});
        BIGRAM.put("你", new String[]{"好", "是", "的", "在吗", "要", "可以", "觉得"});
        BIGRAM.put("您", new String[]{"好", "看", "需要", "的", "这边"});
        BIGRAM.put("谢谢", new String[]{"您", "你", "老板", "支持"});
        BIGRAM.put("你好", new String[]{"请问", "老板", "我想", "在吗"});
        BIGRAM.put("我想", new String[]{"买", "问一下", "看一下", "换", "了解一下"});
        BIGRAM.put("买", new String[]{"手机", "个", "一台", "荣耀"});
        BIGRAM.put("手机", new String[]{"多少钱", "壳", "膜", "有货吗", "保修", "以旧换新"});
        BIGRAM.put("荣耀", new String[]{"手机", "平板", "电脑", "手表", "耳机", "门店"});
        BIGRAM.put("国补", new String[]{"多少", "怎么办理", "后多少钱", "还有吗"});
        BIGRAM.put("以旧换新", new String[]{"补贴多少", "估价", "怎么算", "可以吗"});
        BIGRAM.put("多少钱", new String[]{"？", "一台", "能便宜吗"});
        BIGRAM.put("价格", new String[]{"多少", "优惠", "能少吗"});
        BIGRAM.put("优惠", new String[]{"价", "活动", "多少", "后"});
        BIGRAM.put("库存", new String[]{"有吗", "还剩", "查一下"});
        BIGRAM.put("售后", new String[]{"可以到店处理", "保修", "维修"});
        BIGRAM.put("今天", new String[]{"天气", "几点", "上班", "有活动吗"});
        BIGRAM.put("明天", new String[]{"见", "上午", "下午", "几点"});
        BIGRAM.put("现在", new String[]{"有货", "多少钱", "可以", "在店里"});
        BIGRAM.put("可以", new String[]{"的", "吗", "优惠", "分期吗"});
        BIGRAM.put("没有", new String[]{"问题", "货", "时间"});
        BIGRAM.put("我们", new String[]{"店里", "这边", "的", "有"});
        BIGRAM.put("店里", new String[]{"有货", "有现货", "可以看真机"});
        BIGRAM.put("有货", new String[]{"吗", "的", "现货"});
        BIGRAM.put("分期", new String[]{"免息", "可以吗", "多少期"});
        BIGRAM.put("保修", new String[]{"多久", "一年", "政策"});
        BIGRAM.put("屏幕", new String[]{"多大", "碎了", "贴膜"});
        BIGRAM.put("电池", new String[]{"多大", "续航", "健康度"});
        BIGRAM.put("拍照", new String[]{"怎么样", "效果", "像素"});
        BIGRAM.put("微信", new String[]{"支付", "号", "加一下"});
        BIGRAM.put("支付宝", new String[]{"支付", "付款"});
        BIGRAM.put("好的", new String[]{"收到", "谢谢", "我看一下"});
        BIGRAM.put("收到", new String[]{"谢谢", "好的"});
        BIGRAM.put("稍等", new String[]{"一下", "我查一下"});
        BIGRAM.put("请问", new String[]{"多少钱", "有货吗", "怎么走"});
        BIGRAM.put("老板", new String[]{"你好", "多少钱", "能便宜点吗"});
        BIGRAM.put("中国", new String[]{"移动", "联通", "电信", "银行"});
        BIGRAM.put("工作", new String[]{"顺利", "辛苦了", "安排"});
        BIGRAM.put("学习", new String[]{"进步", "资料", "一下"});
        BIGRAM.put("生日", new String[]{"快乐", "礼物"});
        BIGRAM.put("早上", new String[]{"好", "几点开门"});
        BIGRAM.put("晚上", new String[]{"好", "几点关门", "见"});
        BIGRAM.put("欢迎", new String[]{"光临", "到店体验"});
        BIGRAM.put("活动", new String[]{"价", "到什么时候", "优惠"});
        BIGRAM.put("新款", new String[]{"多少钱", "上市", "有货吗"});
        BIGRAM.put("旧手机", new String[]{"回收", "抵多少钱", "以旧换新"});
        BIGRAM.put("回收", new String[]{"价", "多少钱", "估价"});
        BIGRAM.put("补贴", new String[]{"多少", "后", "怎么领"});
        BIGRAM.put("政府补贴", new String[]{"多少", "怎么办理"});
        BIGRAM.put("到店", new String[]{"体验", "自提", "处理"});
        BIGRAM.put("真机", new String[]{"可以看", "体验"});
        BIGRAM.put("现货", new String[]{"有", "吗", "直接拿"});
        BIGRAM.put("您好", new String[]{"请问", "这款有现货吗", "需要看哪款"});
        BIGRAM.put("这款", new String[]{"多少钱", "有现货吗", "到手价多少", "续航怎么样"});
        BIGRAM.put("到手价", new String[]{"多少", "能再优惠吗"});
        BIGRAM.put("一台", new String[]{"多少钱", "荣耀手机", "够用了"});
        BIGRAM.put("OK", new String[]{"的", "收到", "没问题"});
        BIGRAM.put("云闪付", new String[]{"付款", "办理国补"});
        BIGRAM.put("快充", new String[]{"多少瓦", "充满要多久"});
        // 7.6 与 iOS 同步的联想表（日常+门店）。
        BIGRAM.put("我要", new String[]{"买", "一个", "这个"});
        BIGRAM.put("电话", new String[]{"号码", "联系"});
        BIGRAM.put("地址", new String[]{"在哪里", "发我一下"});
        BIGRAM.put("麻烦", new String[]{"你了", "帮我看一下"});
        BIGRAM.put("马上", new String[]{"到", "来", "帮您查"});
        BIGRAM.put("没问题", new String[]{"，包在我身上"});
        BIGRAM.put("这个", new String[]{"多少钱", "有优惠吗", "怎么样"});
        BIGRAM.put("那个", new String[]{"多少钱", "还有吗"});
        BIGRAM.put("怎么", new String[]{"样", "办", "卖", "操作"});
        BIGRAM.put("什么", new String[]{"时候", "意思", "价格", "配置"});
        BIGRAM.put("有没有", new String[]{"现货", "优惠", "库存"});
        BIGRAM.put("是不是", new String[]{"现货", "国补价", "免息"});
        BIGRAM.put("充电器", new String[]{"多少钱", "原装的吗"});
        BIGRAM.put("钢化膜", new String[]{"贴一下", "多少钱"});
        BIGRAM.put("手机壳", new String[]{"有吗", "多少钱"});
        BIGRAM.put("配置", new String[]{"怎么样", "参数"});
        BIGRAM.put("续航", new String[]{"怎么样", "很强"});
        BIGRAM.put("内存", new String[]{"多大", "够用"});
        BIGRAM.put("恭喜", new String[]{"发财"});
        BIGRAM.put("注意", new String[]{"安全", "休息"});
        BIGRAM.put("辛苦", new String[]{"了"});
        BIGRAM.put("路上", new String[]{"注意安全"});
        BIGRAM.put("到家", new String[]{"跟我说一声"});
        BIGRAM.put("身体", new String[]{"健康"});
        BIGRAM.put("一路", new String[]{"平安"});
        BIGRAM.put("万事", new String[]{"如意"});
        BIGRAM.put("新年", new String[]{"快乐"});
        BIGRAM.put("中秋", new String[]{"快乐"});
        BIGRAM.put("晚安", new String[]{"，早点休息"});
        BIGRAM.put("早上好", new String[]{"呀"});
        BIGRAM.put("在吗", new String[]{"？", "老板"});
        BIGRAM.put("美女", new String[]{"你好"});
        BIGRAM.put("帅哥", new String[]{"你好"});
        BIGRAM.put("先生", new String[]{"您好"});
        BIGRAM.put("女士", new String[]{"您好"});
        BIGRAM.put("一个", new String[]{"手机壳", "充电器"});
        BIGRAM.put("帮我", new String[]{"看一下", "查一下库存", "算一下到手价"});
        BIGRAM.put("查一下", new String[]{"库存", "价格"});
        BIGRAM.put("算一下", new String[]{"到手价", "优惠后多少"});
        BIGRAM.put("发我", new String[]{"一下", "定位", "报价"});
        BIGRAM.put("加我", new String[]{"微信"});
        BIGRAM.put("加您", new String[]{"微信"});
        BIGRAM.put("我想买", new String[]{"手机", "荣耀手机", "个手机壳"});
        BIGRAM.put("买手机", new String[]{"多少钱", "有优惠吗", "推荐一下"});
        BIGRAM.put("这款手机", new String[]{"多少钱", "有现货吗", "续航怎么样"});
        BIGRAM.put("荣耀手机", new String[]{"多少钱", "有优惠吗", "推荐一下"});
        BIGRAM.put("今天晚上", new String[]{"一起吃饭", "早点休息", "见"});
        BIGRAM.put("明天早上", new String[]{"见", "一起出发", "叫我"});
        BIGRAM.put("下班了", new String[]{"回家", "一起吃饭", "吗"});
        BIGRAM.put("到家了", new String[]{"跟我说一声", "休息一下"});
        BIGRAM.put("吃饭了", new String[]{"吗", "没有", "一起"});
        BIGRAM.put("睡了吗", new String[]{"晚安", "早点休息"});
        BIGRAM.put("在干嘛", new String[]{"呢", "忙吗", "吃饭了吗"});
        BIGRAM.put("有空吗", new String[]{"一起吃饭", "帮个忙", "聊聊"});
        BIGRAM.put("方便吗", new String[]{"接电话", "聊一下", "发我一下"});
        BIGRAM.put("帮我", new String[]{"看一下", "查一下库存", "算一下到手价", "拿一下"});
        BIGRAM.put("给我", new String[]{"发一下", "看一下", "拿一下"});
        BIGRAM.put("发给我", new String[]{"一下", "看看", "定位"});
        BIGRAM.put("等我", new String[]{"一下", "一会儿", "马上到"});
        BIGRAM.put("等一下", new String[]{"马上好", "我查一下", "就来"});
        BIGRAM.put("马上就", new String[]{"到", "好", "来"});
        BIGRAM.put("快到了", new String[]{"等我一下", "楼下见"});
        BIGRAM.put("楼下", new String[]{"见", "等你", "超市"});
        BIGRAM.put("楼上", new String[]{"见", "等你", "办公室"});
        BIGRAM.put("店里见", new String[]{"等你", "马上到"});
        BIGRAM.put("国补后", new String[]{"多少钱", "到手价多少", "很划算"});
        BIGRAM.put("优惠后", new String[]{"多少钱", "到手价", "很划算"});
        BIGRAM.put("分期的话", new String[]{"免息吗", "一个月多少钱", "首付多少"});
        BIGRAM.put("以旧换新的话", new String[]{"能抵多少", "怎么操作"});
        BIGRAM.put("新机", new String[]{"到了", "激活了", "好用吗"});
        BIGRAM.put("样机", new String[]{"体验一下", "看一下", "有优惠吗"});
        BIGRAM.put("库存还有", new String[]{"吗", "多少", "不多"});
        BIGRAM.put("还有货", new String[]{"吗", "今天能拿", "不多"});
        BIGRAM.put("没货了", new String[]{"要等几天", "补货中", "预订一下"});
        BIGRAM.put("补货", new String[]{"中", "到了通知我", "要几天"});
        BIGRAM.put("预订", new String[]{"一下", "了", "多久到"});
        BIGRAM.put("预约", new String[]{"一下", "明天", "到店"});
        BIGRAM.put("自提", new String[]{"可以吗", "今天", "店里"});
        BIGRAM.put("送货", new String[]{"上门", "到家", "今天"});
        BIGRAM.put("安装", new String[]{"一下", "好了", "师傅"});
        BIGRAM.put("调试", new String[]{"一下", "好了", "师傅"});
        BIGRAM.put("贴膜", new String[]{"多少钱", "贴一下", "钢化膜"});
        BIGRAM.put("手机壳", new String[]{"有吗", "多少钱", "推荐一下"});
        BIGRAM.put("充电器", new String[]{"多少钱", "原装的吗", "快充的吗"});
        BIGRAM.put("数据线", new String[]{"多少钱", "原装的吗", "快充的吗"});
        BIGRAM.put("耳机", new String[]{"多少钱", "降噪的吗", "推荐一下"});
        BIGRAM.put("手表", new String[]{"多少钱", "有现货吗", "推荐一下"});
        BIGRAM.put("平板", new String[]{"多少钱", "有现货吗", "推荐一下"});
        BIGRAM.put("电脑", new String[]{"多少钱", "有现货吗", "推荐一下"});
        BIGRAM.put("配置参数", new String[]{"发我一下", "看一下", "怎么样"});
        BIGRAM.put("参数", new String[]{"发我一下", "看一下", "怎么样"});
        BIGRAM.put("颜色", new String[]{"有哪几种", "推荐一下", "好看"});
        BIGRAM.put("内存", new String[]{"多大", "够用", "版本"});
        BIGRAM.put("存储", new String[]{"多大", "够用", "版本"});
        BIGRAM.put("续航", new String[]{"怎么样", "很强", "够用"});
        BIGRAM.put("无线充", new String[]{"有吗", "很快", "方便"});
        BIGRAM.put("防水", new String[]{"吗", "等级", "防尘"});
        BIGRAM.put("维修", new String[]{"多少钱", "多久", "网点"});
        BIGRAM.put("换屏", new String[]{"多少钱", "多久", "原装的吗"});
        BIGRAM.put("换电池", new String[]{"多少钱", "多久", "原装的吗"});
        BIGRAM.put("碎屏险", new String[]{"多少钱", "有必要吗", "保多久"});
        BIGRAM.put("延保", new String[]{"多少钱", "有必要吗", "保多久"});
        BIGRAM.put("发票", new String[]{"开一下", "发我一下", "电子的"});
        BIGRAM.put("收据", new String[]{"开一下", "发我一下"});
        BIGRAM.put("合同", new String[]{"签一下", "看一下", "发我一下"});
        BIGRAM.put("身份证", new String[]{"带了吗", "需要", "拍照"});
        BIGRAM.put("花呗", new String[]{"分期", "免息吗", "额度"});
        BIGRAM.put("免息", new String[]{"分期", "吗", "几期"});
        BIGRAM.put("首付", new String[]{"多少", "很低", "免首付吗"});
        BIGRAM.put("月供", new String[]{"多少", "一个月", "压力大吗"});
        BIGRAM.put("估价", new String[]{"一下", "多少", "旧手机"});
        BIGRAM.put("原装", new String[]{"的吗", "正品", "配件"});
        BIGRAM.put("正品", new String[]{"保证", "原装", "放心"});
        BIGRAM.put("全新", new String[]{"未拆封", "正品", "现货"});
        BIGRAM.put("二手", new String[]{"的吗", "几成新", "便宜"});
        BIGRAM.put("九五新", new String[]{"的吗", "便宜", "划算"});
        BIGRAM.put("成色", new String[]{"怎么样", "很好", "几成新"});
        BIGRAM.put("划算", new String[]{"吗", "很划算", "值得买"});
        BIGRAM.put("值得", new String[]{"买吗", "入手", "推荐"});
        BIGRAM.put("推荐", new String[]{"一下", "哪款", "性价比高的"});
        BIGRAM.put("性价比", new String[]{"高", "怎么样", "推荐"});
        BIGRAM.put("旗舰", new String[]{"机", "款", "配置"});
        BIGRAM.put("新款到了", new String[]{"通知我", "看一下", "多少钱"});
        BIGRAM.put("促销", new String[]{"活动", "价", "什么时候结束"});
        BIGRAM.put("赠品", new String[]{"有什么", "送什么", "礼包"});
        BIGRAM.put("礼包", new String[]{"有什么", "送什么", "大礼包"});
        BIGRAM.put("抽奖", new String[]{"中了吗", "活动", "砸金蛋"});
        BIGRAM.put("砸金蛋", new String[]{"中了吗", "活动", "试试"});
        BIGRAM.put("团购", new String[]{"价", "活动", "便宜"});
        BIGRAM.put("秒杀", new String[]{"价", "活动", "抢到了吗"});
        BIGRAM.put("拼单", new String[]{"吗", "一起", "便宜"});
        BIGRAM.put("直播", new String[]{"间", "带货", "优惠"});
        BIGRAM.put("直播间", new String[]{"优惠", "下单", "多少钱"});
        BIGRAM.put("下单", new String[]{"了", "吧", "链接"});
        BIGRAM.put("链接", new String[]{"发我一下", "下单", "看看"});
        BIGRAM.put("二维码", new String[]{"发我一下", "扫一下", "收款"});
        BIGRAM.put("扫码", new String[]{"支付", "付款", "加微信"});
        BIGRAM.put("付款码", new String[]{"出示一下", "扫一下"});
        BIGRAM.put("收款码", new String[]{"发我一下", "扫一下"});
        BIGRAM.put("转账", new String[]{"给你", "收到了吗", "记录"});
        BIGRAM.put("红包", new String[]{"发了", "收到了", "谢谢"});
        BIGRAM.put("退款", new String[]{"到账了吗", "多久", "申请"});
        BIGRAM.put("退货", new String[]{"申请", "多久", "运费"});
        BIGRAM.put("换货", new String[]{"申请", "多久", "有现货吗"});
        BIGRAM.put("快递", new String[]{"到了吗", "单号", "发了吗"});
        BIGRAM.put("包裹", new String[]{"到了吗", "签收了", "放哪了"});
        BIGRAM.put("外卖", new String[]{"到了吗", "点了吗", "吃什么"});
        BIGRAM.put("吃什么", new String[]{"好", "呢", "随便"});
        BIGRAM.put("随便", new String[]{"吃点", "吧", "你定"});
        BIGRAM.put("你定", new String[]{"吧", "吃什么", "去哪"});
        BIGRAM.put("去哪", new String[]{"吃", "玩", "逛"});
        BIGRAM.put("去哪玩", new String[]{"呢", "周末", "一起"});
        BIGRAM.put("周末", new String[]{"去哪玩", "休息", "加班吗"});
        BIGRAM.put("放假", new String[]{"了", "去哪玩", "休息"});
        BIGRAM.put("假期", new String[]{"去哪玩", "休息", "安排"});
        BIGRAM.put("旅游", new String[]{"去哪", "攻略", "一起"});
        BIGRAM.put("出差", new String[]{"去哪", "几天", "注意安全"});
        BIGRAM.put("开会", new String[]{"了", "几点", "在哪"});
        BIGRAM.put("培训", new String[]{"了", "几天", "在哪"});
        BIGRAM.put("考试", new String[]{"了", "加油", "难吗"});
        BIGRAM.put("面试", new String[]{"了", "加油", "怎么样"});
        BIGRAM.put("入职", new String[]{"了", "恭喜", "哪家公司"});
        BIGRAM.put("离职", new String[]{"了", "去哪", "手续"});
        BIGRAM.put("辞职", new String[]{"了", "去哪", "手续"});
        BIGRAM.put("跳槽", new String[]{"了", "去哪", "涨薪了吗"});
        BIGRAM.put("升职", new String[]{"了", "恭喜", "加薪了吗"});
        BIGRAM.put("加薪", new String[]{"了", "恭喜", "多少"});
        BIGRAM.put("发工资", new String[]{"了", "吗", "多少"});
        BIGRAM.put("工资", new String[]{"发了吗", "多少", "到账了吗"});
        BIGRAM.put("奖金", new String[]{"发了吗", "多少", "到账了吗"});
        BIGRAM.put("提成", new String[]{"多少", "发了吗", "到账了吗"});
        BIGRAM.put("业绩", new String[]{"怎么样", "达标了吗", "多少"});
        BIGRAM.put("目标", new String[]{"达成了吗", "多少", "加油"});
        BIGRAM.put("达标", new String[]{"了吗", "恭喜", "加油"});
        BIGRAM.put("加油", new String[]{"呀", "努力", "坚持"});
        BIGRAM.put("努力", new String[]{"工作", "学习", "赚钱"});
        BIGRAM.put("坚持", new String[]{"下去", "就是胜利", "住"});
        BIGRAM.put("成功", new String[]{"了", "恭喜", "上岸"});
        BIGRAM.put("上岸", new String[]{"了", "恭喜", "成功"});
        BIGRAM.put("恭喜", new String[]{"发财", "你", "上岸"});
        BIGRAM.put("发财", new String[]{"了", "恭喜", "暴富"});
        BIGRAM.put("暴富", new String[]{"了", "恭喜", "发财"});
        BIGRAM.put("好运", new String[]{"连连", "常伴", "来"});
        BIGRAM.put("平安", new String[]{"顺利", "喜乐", "健康"});
        BIGRAM.put("健康", new String[]{"长寿", "快乐", "平安"});
        BIGRAM.put("快乐", new String[]{"每一天", "幸福", "安康"});
        BIGRAM.put("幸福", new String[]{"美满", "快乐", "安康"});
        BIGRAM.put("美满", new String[]{"幸福", "家庭", "生活"});
        BIGRAM.put("顺利", new String[]{"平安", "完成", "通过"});
        BIGRAM.put("通过", new String[]{"了", "考试", "审核"});
        BIGRAM.put("审核", new String[]{"通过了吗", "多久", "结果"});
        BIGRAM.put("结果", new String[]{"出来了吗", "怎么样", "通知"});
        BIGRAM.put("通知", new String[]{"我一下", "到了", "发了"});
        BIGRAM.put("消息", new String[]{"收到了吗", "回一下", "发了"});
        BIGRAM.put("回一下", new String[]{"消息", "电话", "我"});
        BIGRAM.put("回电话", new String[]{"给我", "一下", "方便吗"});
        BIGRAM.put("接电话", new String[]{"方便吗", "一下", "了"});
        BIGRAM.put("打电话", new String[]{"给我", "方便吗", "聊一下"});
        BIGRAM.put("聊一下", new String[]{"方便吗", "微信", "电话"});
        BIGRAM.put("聊聊", new String[]{"吧", "微信", "近况"});
        BIGRAM.put("近况", new String[]{"怎么样", "如何", "好吗"});
        BIGRAM.put("最近", new String[]{"怎么样", "忙吗", "好吗"});
        BIGRAM.put("忙吗", new String[]{"最近", "有空吗", "吃饭了吗"});
        BIGRAM.put("累吗", new String[]{"休息一下", "辛苦了", "早点休息"});
        BIGRAM.put("辛苦", new String[]{"了", "你了", "啦"});
        BIGRAM.put("休息", new String[]{"一下", "吧", "好了吗"});
        BIGRAM.put("早点", new String[]{"休息", "睡", "回家"});
        BIGRAM.put("晚点", new String[]{"见", "聊", "回"});
        BIGRAM.put("改天", new String[]{"再聊", "再约", "见"});
        BIGRAM.put("改日", new String[]{"再聊", "再约", "见"});
        BIGRAM.put("下次", new String[]{"再聊", "再约", "见"});
        BIGRAM.put("下回", new String[]{"再聊", "再约", "见"});
        BIGRAM.put("回头", new String[]{"再聊", "再约", "见"});
        BIGRAM.put("回头见", new String[]{"拜拜", "再见"});
        BIGRAM.put("拜拜", new String[]{"晚安", "再见", "回头见"});
        BIGRAM.put("晚安", new String[]{"好梦", "早点休息", "拜拜"});
        BIGRAM.put("好梦", new String[]{"晚安", "成真", "连连"});
        BIGRAM.put("早安", new String[]{"呀", "新的一天", "加油"});
        BIGRAM.put("午安", new String[]{"呀", "休息一下", "好梦"});
        BIGRAM.put("晚安啦", new String[]{"好梦", "拜拜"});
        BIGRAM.put("早上好", new String[]{"呀", "新的一天", "加油"});
        BIGRAM.put("中午好", new String[]{"呀", "吃饭了吗", "休息一下"});
        BIGRAM.put("下午好", new String[]{"呀", "忙吗", "喝茶"});
        BIGRAM.put("晚上好", new String[]{"呀", "吃饭了吗", "休息"});
    }

    /** 无组字时下一词联想：先整词匹配，再末两字/末字。 */
    static List<String> nextWords(String last) {
        List<String> out = new ArrayList<>();
        if (last == null || last.isEmpty()) return out;
        String[] hit = BIGRAM.get(last);
        if (hit == null && last.length() > 2) {
            hit = BIGRAM.get(last.substring(last.length() - 2));
        }
        if (hit == null && last.length() > 1) {
            hit = BIGRAM.get(last.substring(last.length() - 1));
        }
        if (hit != null) {
            // 7.1 联想去重
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String w : hit) {
                if (seen.add(w)) out.add(w);
            }
        }
        return out;
    }

    /** 光标前文字取尾：去标点后最后4字作上下文键。 */
    static String contextTail(String context) {
        if (context == null) return "";
        String t = context.replaceAll(
                "[。？！，、,.!?;；:：\\s]+$", "");
        int cut = Math.max(t.lastIndexOf('。'),
                Math.max(t.lastIndexOf('？'),
                        Math.max(t.lastIndexOf('！'),
                                t.lastIndexOf('，'))));
        if (cut >= 0) t = t.substring(cut + 1);
        return t.length() > 4
                ? t.substring(t.length() - 4) : t;
    }

    /** 表情联想（本地规则）：词->表情，无组字联想栏用。 */
    static String emojiFor(String text) {
        if (text == null) return "";
        String tail = contextTail(text);
        if (tail.contains("谢谢") || tail.contains("感谢")) return "🙏";
        if (tail.contains("生日")) return "🎂";
        if (tail.contains("恭喜") || tail.contains("欢迎")) return "🎉";
        if (tail.contains("好的") || tail.contains("收到")
                || tail.equals("OK")) return "👌";
        if (tail.contains("手机") || tail.contains("荣耀")) return "📱";
        if (tail.contains("优惠") || tail.contains("活动")) return "🎁";
        if (tail.contains("早上")) return "☀️";
        if (tail.contains("晚上")) return "🌙";
        return "";
    }

    /** 整句预测补全：bigram 下一词 + 两步链式短语
     *  （我想->买手机），本地规则、封顶去重。 */
    static List<String> predictCompletion(String context) {
        List<String> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String w : nextWords(contextTail(context))) {
            if (seen.add(w)) out.add(w);
        }
        List<String> chained = new ArrayList<>();
        for (String w : out) {
            for (String next : nextWords(w)) {
                String phrase = w + next;
                if (phrase.length() <= 8 && seen.add(phrase)) {
                    chained.add(phrase);
                }
                if (chained.size() >= 4) break;
            }
            if (chained.size() >= 4) break;
        }
        out.addAll(chained);
        return out.size() > 10 ? out.subList(0, 10) : out;
    }

    static boolean isAssociated(String last, String candidate) {
        for (String w : nextWords(last)) {
            if (w.equals(candidate)
                    || candidate.startsWith(w)) return true;
        }
        return false;
    }

    // ------------------------------------------------ 语音文本修正

    private static final String[][] HOMOPHONE_FIX = {
            {"手鸡", "手机"}, {"荣要", "荣耀"}, {"荣誉手机", "荣耀手机"},
            {"以就换新", "以旧换新"}, {"以旧换新新", "以旧换新"},
            {"国布", "国补"}, {"国部", "国补"}, {"补帖", "补贴"},
            {"以经", "已经"}, {"因该", "应该"}, {"在次", "再次"},
            {"做为", "作为"}, {"帐号", "账号"}, {"登陆", "登录"},
            {"侯选", "候选"}, {"既使", "即使"}, {"必需品", "必需品"},
            {"按装", "安装"}, {"以知", "已知"}, {"分亨", "分享"},
            {"屏目", "屏幕"}, {"电池续航航", "电池续航"},
            {"多少前", "多少钱"}, {"多小钱", "多少钱"},
            {"有没有货货", "有没有货"}, {"保修修", "保修"},
            {"贴莫", "贴膜"}, {"手机壳壳", "手机壳"},
            {"门点", "门店"}, {"店长长", "店长"},
            {"再见见", "再见"}, {"谢谢谢", "谢谢"},
            // 7.1 门店同音加强
            {"云善付", "云闪付"}, {"云闪福", "云闪付"},
            {"一旧换新", "以旧换新"}, {"以旧换心", "以旧换新"},
            {"钢化莫", "钢化膜"}, {"刚化膜", "钢化膜"},
            {"冲电器", "充电器"}, {"保护克", "保护壳"},
            {"旗舰鸡", "旗舰机"}, {"真鸡", "真机"},
            {"样鸡", "样机"}, {"现或", "现货"}, {"现获", "现货"},
            {"库村", "库存"}, {"酷存", "库存"},
            {"到手家", "到手价"}, {"免西", "免息"},
            {"免吸", "免息"}, {"月工", "月供"}, {"月共", "月供"},
            {"言保", "延保"}, {"严保", "延保"},
            {"碎屏线", "碎屏险"}, {"碎屏先", "碎屏险"},
            {"内寸", "内存"}, {"像数", "像素"}, {"象素", "像素"},
            {"摄象头", "摄像头"}, {"快冲", "快充"},
            {"闪冲", "闪充"}, {"平果手机", "苹果手机"},
            {"荣要手机", "荣耀手机"}, {"华伟手机", "华为手机"},
            {"多少米", "多少钱"}, {"有没有现货货", "有没有现货"},
            {"分期付款款", "分期付款"}, {"保修期期", "保修期"},
    };

    private static final Map<Character, String> HOMOPHONE_ALT =
            new LinkedHashMap<>();

    static {
        HOMOPHONE_ALT.put('他', "她它");
        HOMOPHONE_ALT.put('她', "他它");
        HOMOPHONE_ALT.put('它', "他她");
        HOMOPHONE_ALT.put('的', "地得");
        HOMOPHONE_ALT.put('地', "的得");
        HOMOPHONE_ALT.put('得', "的 地".replace(" ", ""));
        HOMOPHONE_ALT.put('在', "再");
        HOMOPHONE_ALT.put('再', "在");
        HOMOPHONE_ALT.put('做', "作坐");
        HOMOPHONE_ALT.put('作', "做");
        HOMOPHONE_ALT.put('买', "卖");
        HOMOPHONE_ALT.put('卖', "买");
        HOMOPHONE_ALT.put('是', "事市");
        HOMOPHONE_ALT.put('事', "是");
        HOMOPHONE_ALT.put('有', "又右");
        HOMOPHONE_ALT.put('又', "有");
        HOMOPHONE_ALT.put('想', "向像");
        HOMOPHONE_ALT.put('向', "想像");
        HOMOPHONE_ALT.put('机', "鸡积");
        HOMOPHONE_ALT.put('鸡', "机");
        HOMOPHONE_ALT.put('要', "耀药");
        HOMOPHONE_ALT.put('耀', "要");
        HOMOPHONE_ALT.put('新', "心薪");
        HOMOPHONE_ALT.put('心', "新");
        HOMOPHONE_ALT.put('钱', "前");
        HOMOPHONE_ALT.put('前', "钱");
        HOMOPHONE_ALT.put('店', "点电");
        HOMOPHONE_ALT.put('点', "店");
        HOMOPHONE_ALT.put('好', "号");
        HOMOPHONE_ALT.put('号', "好");
        HOMOPHONE_ALT.put('看', "砍");
        HOMOPHONE_ALT.put('换', "唤");
        HOMOPHONE_ALT.put('旧', "就");
        HOMOPHONE_ALT.put('就', "旧");
    }

    /** 修正处同音备选：位置 -> 备选字串。 */
    static Map<Integer, String> homophoneAlts(String text) {
        Map<Integer, String> out = new LinkedHashMap<>();
        if (text == null) return out;
        for (int i = 0; i < text.length() && out.size() < 6; i++) {
            String alt = HOMOPHONE_ALT.get(text.charAt(i));
            if (alt == null) continue;
            // 7.1 备选字去重且不含原字
            StringBuilder clean = new StringBuilder();
            for (int j = 0; j < alt.length(); j++) {
                char a = alt.charAt(j);
                if (a != text.charAt(i)
                        && clean.indexOf(String.valueOf(a)) < 0) {
                    clean.append(a);
                }
            }
            if (clean.length() > 0) out.put(i, clean.toString());
        }
        return out;
    }

    private static final String CN_DIGITS = "零一二三四五六七八九";

    private static int cnDigit(char c) {
        if (c == '两') return 2;
        return CN_DIGITS.indexOf(c);
    }

    /** 中文金额转数字：三千五百 -> 3500，一万二 -> 12000。 */
    static long parseCnNumber(String s) {
        long result = 0;
        long section = 0;
        int number = 0;
        int lastUnit = 1;
        boolean any = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int d = cnDigit(c);
            if (d >= 0) {
                number = d;
                any = true;
            } else if (c == '十' || c == '百' || c == '千') {
                int unit = c == '十' ? 10 : c == '百' ? 100 : 1000;
                if (number == 0) number = 1;
                section += (long) number * unit;
                number = 0;
                lastUnit = unit;
                any = true;
            } else if (c == '万' || c == '亿') {
                long unit = c == '万' ? 10000L : 100000000L;
                section += number;
                if (section == 0) section = 1;
                result += section * unit;
                section = 0;
                number = 0;
                lastUnit = (int) Math.min(unit, Integer.MAX_VALUE);
                any = true;
            } else {
                return -1;
            }
        }
        if (!any) return -1;
        if (number != 0) {
            // 末尾省略单位：一万二=12000，三千五=3500
            if (lastUnit >= 10000) section += number * 1000L;
            else if (lastUnit == 1000) section += number * 100L;
            else if (lastUnit == 100) section += number * 10L;
            else section += number;
        }
        return result + section;
    }

    private static String formatAmounts(String text) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (cnDigit(c) > 0 || c == '十') {
                int j = i;
                while (j < text.length()
                        && (cnDigit(text.charAt(j)) >= 0
                        || "十百千万亿".indexOf(text.charAt(j)) >= 0)) {
                    j++;
                }
                String num = text.substring(i, j);
                String after = j < text.length()
                        ? text.substring(j, Math.min(text.length(), j + 2))
                        : "";
                boolean money = after.startsWith("元")
                        || after.startsWith("块")
                        || after.startsWith("万")
                        || num.contains("万") || num.contains("千");
                long value = money ? parseCnNumber(num) : -1;
                if (value > 0 && num.length() >= 2) {
                    out.append(value);
                } else {
                    out.append(num);
                }
                i = j;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    /**
     * 语音自动修正：去口头禅、同音搭配、重复去重、
     * 金额格式化、自动标点。本地规则，诚实边界。
     */
    static String voiceCorrect(String raw) {
        if (raw == null) return "";
        String text = raw.trim().replaceAll("\\s+", "");
        if (text.isEmpty()) return "";
        // 半角标点转全角、重复标点去重
        text = text.replace(",", "，").replace("?", "？")
                .replace("!", "！").replace(";", "；");
        text = text.replaceAll("([，。？！；])\\1+", "$1");
        // 去口头禅（句首/句中填充词）
        text = text.replaceAll("^(嗯+|啊+|额+|呃+|那个|这个那个|就是说|你知道吗|然后呢|对了那个)+", "");
        text = text.replace("就是说", "").replace("你知道吗", "");
        text = text.replaceAll("(嗯+|额+|呃+)(?=[^嗯额呃])", "");
        // 同音搭配修正
        for (String[] fix : HOMOPHONE_FIX) {
            text = text.replace(fix[0], fix[1]);
        }
        // 首富+金额 -> 首付（门店语境）
        text = text.replaceAll("首富(?=[零一二三四五六七八九十两0-9])",
                "首付");
        // 重复去重：代词叠字 + 常用词叠说 + 长片段重复
        // （看看/谢谢/妈妈等正常叠词不在名单内，不误伤）
        text = text.replaceAll("([我你他她这那就都还也])\\1+", "$1");
        text = text.replaceAll("的的+", "的")
                .replaceAll("是是+", "是");
        String[] repeatWords = {"手机", "这个", "那个", "我们",
                "你们", "他们", "荣耀", "门店", "客户", "价格",
                "优惠", "库存", "现货", "国补", "补贴", "分期",
                "保修", "屏幕", "电池", "微信", "支付宝",
                "多少钱", "到手价", "云闪付", "以旧换新"};
        for (String w : repeatWords) {
            while (text.contains(w + w)) {
                text = text.replace(w + w, w);
            }
        }
        for (int len = 4; len >= 3; len--) {
            StringBuilder sb = new StringBuilder();
            int i = 0;
            while (i < text.length()) {
                if (i + len * 2 <= text.length()
                        && text.substring(i, i + len).equals(
                                text.substring(i + len, i + len * 2))) {
                    sb.append(text, i, i + len);
                    i += len * 2;
                } else {
                    sb.append(text.charAt(i));
                    i++;
                }
            }
            text = sb.toString();
        }
        // 句尾语气词
        text = text.replaceAll("(啊|呀|啦|嘛)+([。？！?!.]*)$", "$2");
        text = formatAmounts(text);
        // 分句逗号：连接词/金额分句前（首付/月供）
        text = text.replaceAll(
                "(?<=[^，。？！；])(但是|所以|因为|然后|不过)",
                "，$1");
        text = text.replaceAll(
                "(?<=[0-9块元])(首付|月供)", "，$1");
        text = text.replaceAll(
                "(?<=[息期价])(首付|月供)(?=[0-9零一二三四五六七八九十两])",
                "，$1");
        // 自动标点：疑问 ？，陈述 。
        boolean hasEnd = text.matches(".*[。？！]$");
        if (!hasEnd && text.length() >= 2) {
            if (text.matches(".*(吗|呢|么|多少|有没有|能不能|可以吗|是不是|好不好|行不行|什么时候|哪里|哪儿)$")
                    || text.contains("多少钱")
                    || text.contains("几点")
                    || text.contains("有没有")
                    || text.startsWith("请问")) {
                text += "？";
            } else {
                text += "。";
            }
        }
        text = text.replaceAll("([，。？！；])\\1+", "$1")
                .replace("，。", "。").replace("，？", "？");
        if (!text.equals(raw.trim())) diagVoiceFixes++;
        return text;
    }
}
