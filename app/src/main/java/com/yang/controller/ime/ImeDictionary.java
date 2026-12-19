package com.yang.controller.ime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Built-in simple dictionaries for the YANG IME: pinyin
 * syllables/words -> candidates, English word suggestions,
 * stroke-count + component lookup for 手写找字， emoji and
 * default phrases. Deliberately offline and dependency-free;
 * frequency order is the order inside each entry.
 */
final class ImeDictionary {

    private ImeDictionary() {
    }

    static final Map<String, String> PINYIN = new LinkedHashMap<>();
    static final Map<String, String> COMPONENTS = new LinkedHashMap<>();
    static final Map<Character, Integer> STROKES = new LinkedHashMap<>();

    static final String[] EN_WORDS = {
            "the", "and", "you", "that", "for", "are", "with", "this",
            "have", "from", "they", "will", "what", "when", "your",
            "can", "all", "there", "their", "about", "would", "make",
            "like", "time", "very", "know", "just", "into", "year",
            "good", "some", "could", "them", "than", "then", "look",
            "only", "come", "over", "think", "also", "back", "after",
            "work", "first", "well", "even", "want", "because", "any",
            "these", "give", "most", "hello", "thanks", "thank",
            "please", "sorry", "yes", "okay", "today", "tomorrow",
            "phone", "price", "order", "address", "name", "number",
            "yang", "honor", "store", "customer", "product", "service",
            "meeting", "message", "email", "wifi", "android", "iphone",
    };

    static final String[] EMOJI = {
            "😀", "😁", "😂", "🤣", "😊", "😍", "😘", "😎",
            "🤔", "😅", "😭", "😡", "🥺", "😴", "🤗", "🙏",
            "👍", "👎", "👏", "🙌", "💪", "🤝", "👌", "✌️",
            "❤️", "💔", "🔥", "⭐", "🎉", "🎁", "💰", "📱",
            "💻", "⌚", "🎧", "📷", "🚗", "🏠", "🍚", "☕",
            "🍺", "🌹", "🌞", "🌙", "☁️", "⚡", "✅", "❌",
            "❓", "❗", "💯", "👀", "💬", "📌", "📍", "⏰",
            "😺", "🐶", "🐱", "🌸", "🍀", "🎂", "🧧", "🏆",
    };

    static final String[] DEFAULT_PHRASES = {
            "你好", "谢谢", "好的", "收到", "稍等一下", "马上就来",
            "我看一下", "没问题", "可以的", "辛苦了", "不好意思",
            "请问有什么可以帮您？", "欢迎光临", "这是我们的优惠价",
            "我给您查一下库存", "售后可以到店处理", "祝您生活愉快",
            "晚安", "早上好", "恭喜发财",
    };

    /** Candidates for a pinyin buffer: exact entry first,
     *  then longer keys it prefixes (shortest first), deduped. */
    static List<String> pinyinCandidates(String buffer) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (buffer == null || buffer.isEmpty()) return new ArrayList<>();
        String exact = PINYIN.get(buffer);
        if (exact != null) {
            for (String c : exact.split(" ")) out.add(c);
        }
        List<String> prefixed = new ArrayList<>();
        for (String key : PINYIN.keySet()) {
            if (key.length() > buffer.length()
                    && key.startsWith(buffer)) {
                prefixed.add(key);
            }
        }
        prefixed.sort((a, b) -> a.length() != b.length()
                ? a.length() - b.length() : a.compareTo(b));
        for (String key : prefixed) {
            for (String c : PINYIN.get(key).split(" ")) {
                out.add(c);
                if (out.size() >= 30) break;
            }
            if (out.size() >= 30) break;
        }
        if (out.isEmpty()) out.add(buffer);
        return new ArrayList<>(out);
    }

    static List<String> englishCandidates(String word) {
        List<String> out = new ArrayList<>();
        if (word == null || word.length() < 2) return out;
        String lower = word.toLowerCase(java.util.Locale.ROOT);
        for (String candidate : EN_WORDS) {
            if (candidate.startsWith(lower)
                    && !candidate.equals(lower)) {
                out.add(candidate);
                if (out.size() >= 8) break;
            }
        }
        return out;
    }

    /** T9 digit signature of a pinyin key (abc=2 ... wxyz=9). */
    static String t9Signature(String pinyin) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < pinyin.length(); i++) {
            char c = pinyin.charAt(i);
            if (c >= 'a' && c <= 'c') out.append('2');
            else if (c >= 'd' && c <= 'f') out.append('3');
            else if (c >= 'g' && c <= 'i') out.append('4');
            else if (c >= 'j' && c <= 'l') out.append('5');
            else if (c >= 'm' && c <= 'o') out.append('6');
            else if (c >= 'p' && c <= 's') out.append('7');
            else if (c >= 't' && c <= 'v') out.append('8');
            else if (c >= 'w' && c <= 'z') out.append('9');
        }
        return out.toString();
    }

    /** Pinyin spellings whose T9 signature starts with digits,
     *  exact-length spellings first (for the filter chips). */
    static List<String> t9Spellings(String digits) {
        List<String> exact = new ArrayList<>();
        List<String> longer = new ArrayList<>();
        if (digits == null || digits.isEmpty()) return exact;
        for (String key : PINYIN.keySet()) {
            String sig = t9Signature(key);
            if (sig.equals(digits)) exact.add(key);
            else if (sig.startsWith(digits)) longer.add(key);
        }
        longer.sort((a, b) -> a.length() != b.length()
                ? a.length() - b.length() : a.compareTo(b));
        LinkedHashSet<String> out = new LinkedHashSet<>(exact);
        for (String k : longer) {
            out.add(k);
            if (out.size() >= 12) break;
        }
        return new ArrayList<>(out);
    }

    /** T9 candidates: dictionary entries whose signature starts
     *  with the typed digits; when a spelling filter is chosen,
     *  only that spelling (plus longer keys it prefixes). */
    static List<String> t9Candidates(String digits, String filter) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (digits == null || digits.isEmpty()) return new ArrayList<>();
        if (filter != null && !filter.isEmpty()) {
            return pinyinCandidates(filter);
        }
        List<String> keys = new ArrayList<>();
        for (String key : PINYIN.keySet()) {
            if (t9Signature(key).startsWith(digits)) keys.add(key);
        }
        keys.sort((a, b) -> {
            int ea = t9Signature(a).equals(digits) ? 0 : 1;
            int eb = t9Signature(b).equals(digits) ? 0 : 1;
            if (ea != eb) return ea - eb;
            return a.length() != b.length()
                    ? a.length() - b.length() : a.compareTo(b);
        });
        for (String key : keys) {
            for (String c : PINYIN.get(key).split(" ")) {
                out.add(c);
                if (out.size() >= 30) break;
            }
            if (out.size() >= 30) break;
        }
        return new ArrayList<>(out);
    }

    /** 手写找字： chars matching drawn stroke count and/or a
     *  chosen component （偏旁）, either filter may be empty. */
    static List<String> strokeCandidates(int strokeCount,
                                         String component) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        String byComponent = component == null
                ? null : COMPONENTS.get(component);
        if (byComponent != null) {
            for (int i = 0; i < byComponent.length(); i++) {
                char c = byComponent.charAt(i);
                Integer strokes = STROKES.get(c);
                if (strokeCount <= 0 || strokes == null
                        || Math.abs(strokes - strokeCount) <= 1) {
                    out.add(String.valueOf(c));
                }
            }
        }
        if (strokeCount > 0) {
            for (Map.Entry<Character, Integer> e
                    : STROKES.entrySet()) {
                if (e.getValue() == strokeCount) {
                    out.add(String.valueOf(e.getKey()));
                }
            }
        }
        List<String> list = new ArrayList<>(out);
        return list.size() > 40 ? list.subList(0, 40) : list;
    }

    private static void p(String key, String candidates) {
        PINYIN.put(key, candidates);
    }

    private static void strokes(String chars, int count) {
        for (int i = 0; i < chars.length(); i++) {
            STROKES.put(chars.charAt(i), count);
        }
    }

    static {
        // Words first (exact multi-syllable keys win).
        p("nihao", "你好 拟好"); p("xiexie", "谢谢 谢"); p("women", "我们");
        p("nimen", "你们"); p("tamen", "他们 她们"); p("zhongguo", "中国");
        p("shouji", "手机 首季"); p("diannao", "电脑"); p("gongzuo", "工作");
        p("jintian", "今天"); p("mingtian", "明天"); p("zuotian", "昨天");
        p("xianzai", "现在"); p("shijian", "时间 事件"); p("pengyou", "朋友");
        p("laoshi", "老师"); p("xuesheng", "学生"); p("gongsi", "公司");
        p("dizhi", "地址"); p("dianhua", "电话"); p("weixin", "微信");
        p("zhifubao", "支付宝"); p("kuaidi", "快递"); p("dingdan", "订单");
        p("jiage", "价格"); p("youhui", "优惠"); p("rongyao", "荣耀");
        p("mendian", "门店"); p("kehu", "客户"); p("chanpin", "产品");
        p("shouhou", "售后"); p("weixiu", "维修"); p("kucun", "库存");
        p("xiaoshou", "销售"); p("huodong", "活动"); p("zhekou", "折扣");
        p("mianfei", "免费"); p("shiyong", "使用 实用"); p("wenti", "问题");
        p("fangbian", "方便"); p("kuaisu", "快速"); p("anquan", "安全");
        p("xihuan", "喜欢"); p("zhidao", "知道"); p("juede", "觉得");
        p("keyi", "可以"); p("meiyou", "没有"); p("yijing", "已经");
        p("haiyou", "还有"); p("yinwei", "因为"); p("suoyi", "所以");
        p("danshi", "但是"); p("ruguo", "如果"); p("shenme", "什么");
        p("zenme", "怎么"); p("weishenme", "为什么"); p("nali", "哪里");
        p("duoshao", "多少"); p("shihou", "时候"); p("difang", "地方");
        p("dongxi", "东西"); p("renmen", "人们"); p("haizi", "孩子");
        p("mama", "妈妈"); p("baba", "爸爸"); p("gege", "哥哥");
        p("jiejie", "姐姐"); p("didi", "弟弟"); p("meimei", "妹妹");
        p("zaoshang", "早上"); p("wanshang", "晚上"); p("zhongwu", "中午");
        p("xiawu", "下午"); p("shangwu", "上午"); p("xingqi", "星期");
        p("yuefen", "月份"); p("shengri", "生日"); p("kuaile", "快乐");
        p("gongxi", "恭喜"); p("huanying", "欢迎"); p("guanglin", "光临");
        p("bangmang", "帮忙"); p("bangzhu", "帮助"); p("xuyao", "需要");
        p("xiangyao", "想要"); p("xiwang", "希望"); p("ganxie", "感谢");
        p("duibuqi", "对不起"); p("meiguanxi", "没关系"); p("buhaoyisi", "不好意思");
        p("shaodeng", "稍等"); p("mashang", "马上"); p("likai", "离开");
        p("huilai", "回来"); p("chuqu", "出去"); p("jinlai", "进来");
        p("shangche", "上车"); p("dache", "打车"); p("feiji", "飞机");
        p("huoche", "火车"); p("ditie", "地铁"); p("gongjiao", "公交");
        p("yinhang", "银行"); p("yiyuan", "医院"); p("xuexiao", "学校");
        p("shangdian", "商店"); p("chaoshi", "超市"); p("canting", "餐厅");
        p("jiudian", "酒店"); p("tianqi", "天气"); p("xiayu", "下雨");
        p("taiyang", "太阳"); p("yueliang", "月亮"); p("xingxing", "星星");
        p("haochi", "好吃"); p("haokan", "好看"); p("haoting", "好听");
        p("piaoliang", "漂亮"); p("congming", "聪明"); p("nuli", "努力");
        p("xuexi", "学习"); p("kaoshi", "考试"); p("chengji", "成绩");
        p("qianbao", "钱包"); p("yifu", "衣服"); p("xiezi", "鞋子");
        p("maozi", "帽子"); p("yanjing", "眼镜"); p("shubao", "书包");
        p("yaoshi", "钥匙"); p("chongdian", "充电"); p("dianchi", "电池");
        p("pingmu", "屏幕"); p("xiangji", "相机"); p("zhaopian", "照片");
        p("shipin", "视频"); p("yinyue", "音乐"); p("dianying", "电影");
        p("youxi", "游戏"); p("wangluo", "网络"); p("ruanjian", "软件");
        p("xitong", "系统"); p("gengxin", "更新"); p("anzhuang", "安装");
        p("xiazai", "下载"); p("shangchuan", "上传"); p("baocun", "保存");
        p("shanchu", "删除"); p("fuzhi", "复制"); p("zhantie", "粘贴");
        p("jianqie", "剪切"); p("chexiao", "撤销"); p("queren", "确认");
        p("quxiao", "取消"); p("fanhui", "返回"); p("guanbi", "关闭");
        p("dakai", "打开"); p("guanji", "关机"); p("kaiji", "开机");
        p("chongqi", "重启"); p("shebei", "设备"); p("shoujihao", "手机号");
        p("erweima", "二维码"); p("saoma", "扫码"); p("fukuan", "付款");
        p("shoukuan", "收款"); p("zhuanzhang", "转账"); p("hongbao", "红包");
        p("youxiangka", "优惠卡"); p("baoxiu", "保修"); p("huanji", "换机");
        p("tuihuo", "退货"); p("huanhuo", "换货"); p("fapiao", "发票");
        p("shouju", "收据"); p("hetong", "合同"); p("qianming", "签名");
        p("gongzi", "工资"); p("jiangjin", "奖金"); p("yeji", "业绩");
        p("mubiao", "目标"); p("jihua", "计划"); p("anpai", "安排");
        p("huiyi", "会议"); p("peixun", "培训"); p("dianzhang", "店长");
        p("dianyuan", "店员"); p("tongshi", "同事"); p("lingdao", "领导");
        p("laoban", "老板"); p("yuan gong", "员工"); p("yuangong", "员工");

        // Single syllables.
        p("a", "啊 阿 呵"); p("ai", "爱 哎 挨 矮 艾"); p("an", "安 按 案 暗 岸");
        p("ang", "昂 盎"); p("ao", "奥 傲 熬 凹 袄"); p("ba", "把 吧 八 爸 拔 霸");
        p("bai", "白 百 摆 败 拜"); p("ban", "办 半 班 板 版 搬 伴");
        p("bang", "帮 棒 榜 绑 磅"); p("bao", "包 宝 抱 报 保 薄 饱 爆");
        p("bei", "被 北 备 背 杯 辈 悲 碑"); p("ben", "本 奔 笨");
        p("bi", "比 必 笔 币 避 毕 闭 壁 鼻"); p("bian", "边 变 便 编 遍 扁 辩");
        p("biao", "表 标 彪"); p("bie", "别 瘪"); p("bin", "宾 滨 彬");
        p("bing", "并 病 冰 兵 饼 丙"); p("bo", "波 博 播 拨 薄 伯 泊");
        p("bu", "不 部 步 布 补 捕"); p("cai", "才 菜 采 材 财 猜 裁");
        p("can", "参 餐 残 蚕 惨"); p("cang", "藏 仓 苍 舱"); p("cao", "草 操 曹 槽");
        p("ce", "测 侧 策 册 厕"); p("ceng", "层 曾 蹭"); p("cha", "查 茶 差 插 察 叉");
        p("chai", "拆 柴 差"); p("chan", "产 颤 缠 铲 阐"); p("chang", "长 场 常 唱 厂 尝 肠");
        p("chao", "超 朝 潮 抄 炒 吵"); p("che", "车 撤 彻 扯"); p("chen", "陈 沉 晨 尘 臣 趁");
        p("cheng", "成 城 程 称 乘 承 诚 橙"); p("chi", "吃 持 迟 尺 齿 池 赤 翅");
        p("chong", "重 冲 充 虫 崇 宠"); p("chou", "抽 愁 仇 丑 臭 筹");
        p("chu", "出 处 除 初 触 储 厨 础"); p("chuan", "传 穿 船 川 串 喘");
        p("chuang", "创 床 窗 闯 疮"); p("chui", "吹 垂 锤"); p("chun", "春 纯 唇 蠢");
        p("ci", "次 此 词 刺 辞 磁 慈"); p("cong", "从 丛 匆 聪 葱");
        p("cou", "凑"); p("cu", "粗 促 醋 簇"); p("cun", "存 村 寸");
        p("cuo", "错 措 搓 挫"); p("da", "大 打 答 达 搭"); p("dai", "代 带 待 袋 戴 贷 呆");
        p("dan", "但 单 担 淡 蛋 弹 胆 丹"); p("dang", "当 党 档 挡 荡");
        p("dao", "到 道 倒 刀 导 岛 盗 稻"); p("de", "的 得 德 地");
        p("dei", "得"); p("deng", "等 灯 登 邓 瞪 凳"); p("di", "地 第 低 底 弟 递 滴 敌 迪");
        p("dian", "点 电 店 典 垫 殿 颠"); p("diao", "调 掉 吊 雕 钓 刁");
        p("die", "跌 叠 碟 爹 蝶"); p("ding", "定 顶 丁 订 钉 鼎");
        p("dong", "东 动 懂 冬 洞 冻 栋"); p("dou", "都 斗 豆 抖 逗 陡");
        p("du", "度 读 独 毒 肚 堵 渡 杜"); p("duan", "段 短 断 端 锻");
        p("dui", "对 队 堆 兑"); p("dun", "顿 吨 蹲 盾 钝"); p("duo", "多 朵 躲 夺 哆");
        p("e", "额 恶 饿 鹅 俄 哦 遏"); p("en", "恩 嗯"); p("er", "而 二 儿 耳 尔 饵");
        p("fa", "发 法 罚 乏 伐"); p("fan", "反 饭 范 翻 烦 凡 返 犯 泛");
        p("fang", "方 放 房 防 访 纺 芳"); p("fei", "飞 非 费 肥 废 肺 沸 啡");
        p("fen", "分 份 粉 愤 奋 纷 氛 坟"); p("feng", "风 封 丰 峰 蜂 疯 锋 凤 缝");
        p("fo", "佛"); p("fou", "否"); p("fu", "福 服 父 负 付 副 妇 富 扶 浮 幅 府 腐 赋");
        p("ga", "嘎 尬"); p("gai", "该 改 盖 概 钙"); p("gan", "干 敢 感 赶 肝 甘 杆");
        p("gang", "刚 钢 港 岗 缸 纲"); p("gao", "高 告 搞 稿 膏 糕");
        p("ge", "个 哥 歌 格 隔 革 葛 鸽 阁"); p("gei", "给"); p("gen", "跟 根 艮");
        p("geng", "更 耕 耿 梗"); p("gong", "工 公 共 功 供 宫 攻 弓 恭 贡");
        p("gou", "够 购 构 狗 沟 钩 苟"); p("gu", "古 股 故 顾 骨 鼓 孤 谷 估 固");
        p("gua", "挂 刮 瓜 寡 卦"); p("guai", "怪 乖 拐"); p("guan", "关 管 观 官 馆 惯 冠 罐");
        p("guang", "光 广 逛 框"); p("gui", "贵 归 规 鬼 柜 轨 桂 跪 龟");
        p("gun", "滚 棍"); p("guo", "国 过 果 锅 郭 裹"); p("ha", "哈 蛤");
        p("hai", "还 海 害 孩 咳 亥"); p("han", "汉 喊 寒 含 汗 韩 函 旱 憾");
        p("hang", "行 航 杭 巷"); p("hao", "好 号 耗 浩 豪 嚎 皓");
        p("he", "和 何 河 合 喝 盒 贺 荷 核 鹤"); p("hei", "黑 嘿");
        p("hen", "很 狠 痕 恨"); p("heng", "横 衡 恒 哼"); p("hong", "红 宏 洪 鸿 虹 轰 烘");
        p("hou", "后 候 厚 猴 吼 喉"); p("hu", "湖 户 护 呼 胡 虎 互 壶 糊 弧 狐");
        p("hua", "话 花 华 化 画 划 滑 哗"); p("huai", "坏 怀 淮 槐");
        p("huan", "换 还 环 欢 缓 幻 患 唤 焕"); p("huang", "黄 皇 慌 谎 晃 凰 煌");
        p("hui", "会 回 汇 惠 灰 挥 辉 毁 慧 徽"); p("hun", "婚 混 魂 昏 荤");
        p("huo", "活 火 货 获 伙 惑 霍 豁"); p("ji", "机 几 级 记 极 急 技 际 积 寄 既 激 吉 迹 疾 籍");
        p("jia", "家 加 价 假 甲 驾 嘉 夹 佳 架"); p("jian", "见 建 件 间 简 检 健 剑 键 渐 坚 监 剪 兼 肩");
        p("jiang", "将 讲 奖 江 降 酱 姜 疆 僵"); p("jiao", "叫 教 交 角 脚 较 觉 饺 焦 娇 郊 浇 骄");
        p("jie", "接 节 解 界 借 街 姐 介 杰 洁 结 戒 届 捷 揭");
        p("jin", "进 近 金 今 仅 紧 尽 劲 斤 禁 锦 津 晋");
        p("jing", "经 精 京 静 境 警 景 敬 镜 竞 净 井 惊 晶");
        p("jiong", "窘 炯"); p("jiu", "就 九 久 酒 救 旧 究 纠 揪 灸");
        p("ju", "局 句 具 据 举 剧 聚 距 居 巨 拒 俱 鞠 橘");
        p("juan", "卷 捐 娟 倦 眷"); p("jue", "觉 决 绝 角 掘 倔 爵");
        p("jun", "军 均 君 俊 菌 峻 骏"); p("ka", "卡 咔 咖"); p("kai", "开 楷 凯 慨");
        p("kan", "看 刊 砍 坎 勘"); p("kang", "康 抗 扛 慷 炕");
        p("kao", "考 靠 烤 拷"); p("ke", "可 科 客 课 克 刻 渴 壳 颗 咳 柯");
        p("ken", "肯 啃 恳"); p("keng", "坑 吭"); p("kong", "空 孔 恐 控");
        p("kou", "口 扣 抠 寇"); p("ku", "哭 库 苦 酷 裤 枯 窟");
        p("kua", "跨 夸 垮 胯"); p("kuai", "快 块 筷 侩"); p("kuan", "款 宽 髋");
        p("kuang", "狂 框 矿 况 旷 筐"); p("kui", "亏 溃 葵 愧 魁 窥");
        p("kun", "困 昆 捆 坤"); p("kuo", "扩 括 阔 廓"); p("la", "拉 啦 辣 腊 喇 垃");
        p("lai", "来 赖 莱 癞"); p("lan", "蓝 栏 懒 烂 兰 览 拦 澜 篮");
        p("lang", "浪 郎 狼 朗 廊 榔"); p("lao", "老 劳 捞 牢 姥 酪 烙");
        p("le", "了 乐 勒 肋"); p("lei", "类 累 雷 泪 垒 磊 蕾 肋");
        p("leng", "冷 愣 棱"); p("li", "里 力 理 利 立 历 李 礼 丽 厉 例 励 粒 黎 梨 离 吏");
        p("lian", "联 连 练 脸 恋 廉 链 莲 帘"); p("liang", "两 量 亮 凉 梁 良 粮 谅 辆");
        p("liao", "聊 料 疗 辽 廖 撩"); p("lie", "列 烈 裂 猎 劣");
        p("lin", "林 临 邻 淋 琳 鳞 麟"); p("ling", "领 零 灵 另 龄 铃 凌 陵 玲 菱");
        p("liu", "六 流 留 刘 柳 溜 硫 瘤"); p("long", "龙 隆 笼 聋 拢 陇");
        p("lou", "楼 漏 搂 陋 篓"); p("lu", "路 录 陆 露 鹿 卢 炉 卤 鲁 碌");
        p("lv", "绿 律 旅 吕 屡 滤 铝"); p("luan", "乱 卵 峦 孪");
        p("lue", "略 掠"); p("lun", "论 轮 伦 沦"); p("luo", "落 罗 络 骆 萝 锣 逻 裸");
        p("ma", "马 妈 吗 麻 骂 码 抹 玛"); p("mai", "买 卖 麦 迈 脉 埋 霾");
        p("man", "满 慢 漫 蛮 瞒 蔓 馒"); p("mang", "忙 芒 茫 盲 莽");
        p("mao", "毛 猫 帽 冒 茂 贸 矛 卯"); p("me", "么 麽"); p("mei", "没 美 每 梅 妹 眉 媒 霉 煤 枚");
        p("men", "们 门 闷 扪"); p("meng", "梦 猛 盟 蒙 孟 檬 萌");
        p("mi", "米 密 迷 蜜 秘 眯 弥 谜"); p("mian", "面 免 棉 绵 勉 眠 缅");
        p("miao", "秒 苗 妙 描 庙 瞄 渺"); p("mie", "灭 蔑 咩");
        p("min", "民 敏 闽 悯 皿"); p("ming", "名 明 命 鸣 铭 茗 冥");
        p("mo", "模 末 莫 墨 默 摸 磨 魔 膜 陌 沫"); p("mou", "某 谋 牟 眸");
        p("mu", "目 木 母 幕 慕 墓 牧 亩 牡 沐"); p("na", "那 拿 哪 纳 娜 呐 捺");
        p("nai", "奶 乃 耐 奈"); p("nan", "男 南 难 楠 喃"); p("nang", "囊 馕");
        p("nao", "脑 闹 恼 挠 瑙"); p("ne", "呢 讷"); p("nei", "内 馁");
        p("nen", "嫩"); p("neng", "能"); p("ni", "你 尼 泥 逆 拟 腻 妮 倪");
        p("nian", "年 念 黏 碾 捻"); p("niang", "娘 酿"); p("niao", "鸟 尿 袅");
        p("nie", "捏 聂 涅 镍 孽"); p("nin", "您"); p("ning", "宁 凝 拧 柠 泞");
        p("niu", "牛 扭 钮 妞 纽"); p("nong", "农 弄 浓 脓"); p("nou", "耨");
        p("nu", "怒 努 奴"); p("nv", "女"); p("nuan", "暖"); p("nue", "虐 疟");
        p("nuo", "诺 挪 懦 糯"); p("ou", "欧 偶 呕 鸥 殴"); p("pa", "怕 爬 帕 趴 扒 啪");
        p("pai", "拍 派 排 牌 徘 湃"); p("pan", "盘 判 盼 攀 潘 畔 磐");
        p("pang", "旁 胖 庞 彷 螃"); p("pao", "跑 泡 炮 抛 袍 咆");
        p("pei", "配 陪 赔 培 佩 沛 裴"); p("pen", "盆 喷"); p("peng", "朋 碰 捧 棚 鹏 蓬 澎 彭");
        p("pi", "批 皮 披 疲 辟 屁 脾 痞 啤 霹"); p("pian", "片 篇 偏 骗 翩 扁");
        p("piao", "票 漂 飘 瓢 嫖"); p("pie", "撇 瞥"); p("pin", "品 拼 贫 频 聘 拚");
        p("ping", "平 评 瓶 屏 凭 苹 坪 萍"); p("po", "破 坡 泼 迫 婆 魄 颇");
        p("pou", "剖 裒"); p("pu", "普 铺 扑 朴 葡 菩 谱 瀑 浦");
        p("qi", "起 其 气 七 期 奇 器 企 汽 骑 棋 旗 弃 妻 欺 戚 漆 契 祈 启");
        p("qia", "恰 掐 卡 洽"); p("qian", "前 千 钱 欠 签 浅 迁 潜 牵 谦 铅 乾 歉 嵌");
        p("qiang", "强 抢 枪 墙 腔 呛 蔷"); p("qiao", "桥 巧 敲 悄 翘 俏 乔 侨 撬");
        p("qie", "切 且 怯 窃 茄 锲"); p("qin", "亲 勤 琴 侵 秦 寝 擒 禽 芹");
        p("qing", "请 情 青 清 轻 庆 倾 晴 卿 擎"); p("qiong", "穷 琼 穹");
        p("qiu", "求 秋 球 丘 邱 囚 酋 裘"); p("qu", "去 取 区 曲 趣 驱 屈 渠 娶 觑");
        p("quan", "全 权 圈 泉 拳 劝 券 犬 诠"); p("que", "却 缺 确 雀 鹊 瘸");
        p("qun", "群 裙"); p("ran", "然 燃 染 冉"); p("rang", "让 嚷 壤 攘");
        p("rao", "绕 饶 扰 娆"); p("re", "热 惹"); p("ren", "人 任 认 忍 仁 刃 纫 妊");
        p("reng", "仍 扔"); p("ri", "日"); p("rong", "容 溶 荣 融 绒 戎 冗 蓉");
        p("rou", "肉 柔 揉 蹂"); p("ru", "如 入 乳 儒 辱 茹 汝 褥");
        p("ruan", "软 阮"); p("rui", "瑞 睿 芮 蕊 锐"); p("run", "润 闰");
        p("ruo", "若 弱 诺"); p("sa", "撒 洒 萨 飒"); p("sai", "赛 塞 腮 鳃");
        p("san", "三 散 伞 叁"); p("sang", "桑 丧 嗓"); p("sao", "扫 骚 嫂 搔 臊");
        p("se", "色 涩 瑟 塞"); p("sen", "森"); p("seng", "僧");
        p("sha", "杀 沙 傻 纱 刹 啥 厦 煞"); p("shai", "晒 筛 骰");
        p("shan", "山 闪 善 扇 衫 删 杉 珊 陕 擅 膳"); p("shang", "上 商 伤 赏 尚 裳 晌");
        p("shao", "少 烧 绍 稍 哨 勺 芍 韶"); p("she", "设 社 舍 蛇 射 涉 奢 赦 摄");
        p("shei", "谁"); p("shen", "深 身 神 审 伸 沈 慎 肾 申 绅 渗");
        p("sheng", "生 声 省 胜 升 圣 盛 绳 剩 牲 笙"); p("shi", "是 时 事 十 使 试 式 师 诗 始 势 石 市 识 失 食 实 史 适 室 视 士 释 施 湿 狮 尸");
        p("shou", "手 受 收 首 守 授 售 瘦 寿 兽 狩"); p("shu", "书 数 树 输 术 述 属 舒 熟 束 叔 殊 暑 梳 蔬 淑 枢");
        p("shua", "刷 耍 唰"); p("shuai", "帅 摔 衰 甩"); p("shuan", "栓 涮 拴");
        p("shuang", "双 爽 霜 孀"); p("shui", "水 睡 税 谁"); p("shun", "顺 瞬 舜 吮");
        p("shuo", "说 硕 朔 哆"); p("si", "四 思 似 死 私 司 丝 寺 撕 肆 嗣 饲");
        p("song", "送 松 宋 耸 颂 讼 诵"); p("sou", "搜 嗽 馊 嗖 擞");
        p("su", "苏 速 素 诉 俗 肃 宿 塑 酥 粟"); p("suan", "算 酸 蒜");
        p("sui", "随 岁 碎 隧 隋 穗 髓"); p("sun", "孙 损 笋 榫");
        p("suo", "所 索 锁 缩 唆 梭 琐"); p("ta", "他 她 它 踏 塔 塌 拓 獭");
        p("tai", "太 台 态 泰 抬 胎 汰 苔"); p("tan", "谈 探 弹 摊 坦 叹 贪 滩 潭 痰 碳 坛");
        p("tang", "唐 堂 糖 躺 烫 汤 塘 棠 膛"); p("tao", "套 讨 桃 逃 淘 陶 掏 涛 葡");
        p("te", "特 忑"); p("teng", "疼 腾 藤 誊"); p("ti", "提 题 体 替 踢 梯 剃 涕 屉 啼");
        p("tian", "天 田 甜 填 舔 添 恬 腆"); p("tiao", "条 跳 调 挑 眺 迢");
        p("tie", "铁 贴 帖"); p("ting", "听 停 厅 庭 挺 艇 亭 汀");
        p("tong", "同 通 痛 统 童 铜 筒 桶 彤 桐"); p("tou", "头 投 透 偷 骰");
        p("tu", "图 土 突 涂 途 吐 兔 屠 凸"); p("tuan", "团 湍 抟");
        p("tui", "推 退 腿 颓 蜕"); p("tun", "吞 屯 臀 豚"); p("tuo", "托 脱 拖 妥 拓 驼 唾 椭");
        p("wa", "哇 瓦 挖 娃 蛙 袜 洼"); p("wai", "外 歪 崴"); p("wan", "万 完 晚 玩 碗 弯 湾 腕 挽 丸 顽");
        p("wang", "王 网 忘 望 往 旺 妄 亡 汪"); p("wei", "为 位 未 味 围 伟 卫 危 威 喂 尾 维 谓 慰 胃 微 巍 违 唯");
        p("wen", "问 文 闻 温 稳 纹 吻 蚊 雯"); p("weng", "翁 嗡 瓮");
        p("wo", "我 握 窝 卧 沃 涡 蜗"); p("wu", "无 五 物 午 务 武 屋 误 伍 舞 雾 悟 勿 吴 巫 乌 侮");
        p("xi", "西 喜 系 细 希 息 洗 戏 吸 稀 溪 牺 夕 昔 惜 席 袭 媳 熙 析 锡 膝 嘻");
        p("xia", "下 夏 虾 吓 峡 霞 瞎 侠 辖"); p("xian", "先 线 现 限 险 鲜 县 显 献 仙 弦 嫌 咸 贤 纤 宪 陷 羡");
        p("xiang", "想 向 相 香 像 项 响 乡 象 享 箱 详 祥 巷 翔 镶");
        p("xiao", "小 笑 校 效 消 晓 销 萧 孝 啸 宵 潇 逍");
        p("xie", "些 写 谢 鞋 协 斜 泄 卸 械 歇 蟹 邪 胁 屑 携");
        p("xin", "心 新 信 欣 辛 薪 馨 鑫 芯 衅"); p("xing", "行 性 星 形 醒 兴 幸 型 姓 刑 腥 杏 猩");
        p("xiong", "熊 兄 胸 雄 凶 汹"); p("xiu", "修 休 秀 绣 袖 羞 锈 嗅 朽");
        p("xu", "需 许 续 序 徐 虚 绪 蓄 叙 须 嘘 墟 絮 旭");
        p("xuan", "选 宣 旋 悬 炫 玄 轩 喧 绚"); p("xue", "学 雪 血 穴 靴 薛 削");
        p("xun", "寻 训 讯 巡 迅 询 循 旬 熏 驯 汛 逊");
        p("ya", "呀 牙 压 雅 哑 鸭 芽 涯 押 崖 轧"); p("yan", "眼 言 严 演 研 烟 盐 沿 厌 延 颜 掩 燕 雁 焉 阎 艳 验 彦 岩 淹 宴");
        p("yang", "样 阳 养 杨 扬 羊 洋 氧 央 秧 仰 痒 漾 殃 鸯");
        p("yao", "要 药 摇 咬 腰 邀 遥 耀 窑 妖 谣 肴 钥 舀");
        p("ye", "也 业 夜 叶 爷 野 液 耶 咽 冶 曳"); p("yi", "一 以 已 意 医 衣 依 议 义 益 异 易 移 疑 亿 艺 忆 宜 姨 椅 毅 亦 役 译 翼 溢 逸 怡 倚");
        p("yin", "因 音 银 印 引 饮 隐 阴 姻 殷 吟 茵 淫 瘾");
        p("ying", "应 英 影 营 迎 硬 赢 映 鹰 婴 樱 莹 萤 盈 颖");
        p("yo", "哟 唷"); p("yong", "用 永 勇 拥 泳 咏 涌 庸 雍 佣 踊");
        p("you", "有 又 由 友 游 油 优 右 幼 邮 尤 悠 忧 诱 幽 柚 釉 犹");
        p("yu", "于 与 雨 玉 鱼 语 育 遇 余 予 欲 域 宇 羽 愉 渔 愈 愚 誉 喻 狱 浴 寓 郁 御 屿");
        p("yuan", "元 员 远 愿 院 原 园 圆 源 缘 援 袁 怨 渊 冤 猿");
        p("yue", "月 越 约 乐 阅 悦 岳 粤 跃 钥"); p("yun", "云 运 晕 允 孕 韵 匀 耘 陨 蕴");
        p("za", "杂 砸 咋 匝"); p("zai", "在 再 载 灾 栽 宰 仔"); p("zan", "赞 暂 攒 咱 昝");
        p("zang", "藏 脏 赃 葬 臧"); p("zao", "早 造 遭 糟 澡 灶 枣 燥 噪 躁 凿");
        p("ze", "则 责 择 泽 啧"); p("zei", "贼"); p("zen", "怎 谮");
        p("zeng", "增 赠 曾 憎 锃"); p("zha", "炸 扎 渣 榨 闸 眨 栅 诈 乍");
        p("zhai", "摘 宅 债 窄 斋 寨"); p("zhan", "站 战 展 占 斩 沾 粘 盏 栈 颤 绽 詹");
        p("zhang", "张 章 长 涨 帐 账 掌 仗 障 彰 樟 瘴");
        p("zhao", "找 照 招 赵 朝 召 兆 沼 昭 罩 肇"); p("zhe", "这 者 折 哲 遮 蔗 辙 浙 辄");
        p("zhen", "真 镇 阵 针 珍 诊 震 振 侦 贞 枕 斟 甄 臻");
        p("zheng", "正 政 整 证 争 征 郑 蒸 挣 帧 筝 怔 铮");
        p("zhi", "之 只 知 直 指 至 志 制 质 治 致 智 置 职 执 纸 值 止 支 汁 枝 织 脂 秩 殖 滞 峙 掷 炙");
        p("zhong", "中 重 种 钟 终 忠 衷 肿 仲 众 盅 锺");
        p("zhou", "周 洲 州 皱 宙 舟 骤 肘 咒 粥 帚"); p("zhu", "住 主 注 猪 助 祝 诸 柱 逐 筑 株 珠 煮 嘱 铸 驻 拄 伫 蛀");
        p("zhua", "抓 爪"); p("zhuai", "拽"); p("zhuan", "转 专 传 砖 赚 撰 篆 馔");
        p("zhuang", "装 状 庄 撞 壮 妆 桩 幢"); p("zhui", "追 坠 锥 赘 缀");
        p("zhun", "准 谆"); p("zhuo", "桌 捉 卓 拙 灼 酌 啄 浊 镯");
        p("zi", "子 自 字 资 紫 仔 姿 滋 咨 籽 淄 梓 孜");
        p("zong", "总 宗 纵 综 踪 鬃 粽"); p("zou", "走 奏 揍 邹 陬");
        p("zu", "组 足 租 祖 族 阻 卒 诅"); p("zuan", "钻 纂 攥");
        p("zui", "最 罪 嘴 醉 咀"); p("zun", "尊 遵 樽"); p("zuo", "做 作 左 坐 座 昨 琢 佐 凿 柞");

        COMPONENTS.put("氵", "江河湖海清流深浅温凉洗法注活派浪潮湿满港湾渔泪汗油酒汤池沙沉浮");
        COMPONENTS.put("木", "林森树枝根松柏梅桃李杏杨柳桥机板村材松极构枪柜架校样检");
        COMPONENTS.put("口", "吃喝叫喊唱吸吹呼味咬含吐吵听吗呢吧啊呀哦哈咔咕哇咽喉唇");
        COMPONENTS.put("日", "明晴晚早春时昨晚晨景暑暖暗晒晓映晖普晶智暂暮暴");
        COMPONENTS.put("月", "朋服脑脚脸肚肠肝肺腰腿膀臂膝肩背胃肾胆脾胸膜");
        COMPONENTS.put("山", "峰岭岩峡岛岸岳崇峻峭崩崖嵌崭嵩");
        COMPONENTS.put("人", "你他她们今从众休位住体何作使信倍健像傻傲儒");
        COMPONENTS.put("手", "打把抱拉推排挂接控探摸擦摆摇握拳掌指");
        COMPONENTS.put("扌", "打把抱拉推排挂接控探摸擦摆摇握扶批披拔拖招拼拾拿");
        COMPONENTS.put("心", "思念想意愿感恩悲愁愿慧慕慰慈慌懂慢懒愉慨");
        COMPONENTS.put("忄", "情快慢忙怕恨悔懂愉慨懒慌惜惨慎");
        COMPONENTS.put("言", "话说语请谁谢让记认许论证评识诉词诗诚该详试");
        COMPONENTS.put("讠", "话说语请谁谢让记认许论证评识诉词诗诚该详试订计讨训讯");
        COMPONENTS.put("女", "她妈姐妹奶姑姨娘婚嫁娶婆媳嫂娇嫩妙");
        COMPONENTS.put("子", "字学孩孙孤孔存季孟孜孝孵");
        COMPONENTS.put("土", "地场城坏坐块坚坛坡坦坪培基塔塞填境壁");
        COMPONENTS.put("金", "钱银铁铜钟针钉钩铃锁镜键锋锐铸锻");
        COMPONENTS.put("钅", "钱银铁铜钟针钉钩铃锁镜键锋锐铸锻钦钳钻");
        COMPONENTS.put("火", "灯炎烧烤烟烦热烈煮照燃爆炒炉灶灿烂");
        COMPONENTS.put("王", "玩环球理珠珍现班琴瑟瑞瑕璃");
        COMPONENTS.put("石", "破硬研码砖碎碰碗碟磁础碑磊碌");
        COMPONENTS.put("目", "眼睡睛看盯盲相省眉盾眨眠睦瞄瞧");
        COMPONENTS.put("足", "路跑跳踢踩跟距跨跃跪蹄蹲躁");
        COMPONENTS.put("⻊", "路跑跳踢踩跟距跨跃跪蹄蹲躁");
        COMPONENTS.put("车", "轮转轻载辆辈输辕辖轨轧轩软轰");
        COMPONENTS.put("雨", "雪雷雾霜露霞零需震霄霉霍霖");
        COMPONENTS.put("贝", "财货责贵费资贺赁赂贼贿赎赠赢");
        COMPONENTS.put("马", "骑驾验骆驼骄骂驶驻驴骏腾骚");
        COMPONENTS.put("鸟", "鸡鸭鹅鸽鹰鸦鸣鸥鹊鹦鹭");
        COMPONENTS.put("鱼", "鲜鲸鲨鲤鲫鲍鳄鳗鳞");
        COMPONENTS.put("虫", "蛇蜂蝶蚂蚁蚊蝇蛙蛛蜻蜓螂");
        COMPONENTS.put("艹", "花草茶菜药荷莲菊萍菇芽苗茂荣获落蓝藏薄");
        COMPONENTS.put("竹", "笑笔第等答算管箱篇简篮筷签筒箭");
        COMPONENTS.put("⺮", "笑笔第等答算管箱篇简篮筷签筒箭");
        COMPONENTS.put("衣", "装袋被裤裙袖袜袍裕裂裹");
        COMPONENTS.put("衤", "被裤裙袖袜袍裕补衬衫袄");
        COMPONENTS.put("食", "饭饱饿馆饼饺馒馄饥饮饰");
        COMPONENTS.put("饣", "饭饱饿馆饼饺馒馄饥饮饰饲");
        COMPONENTS.put("门", "问间闻闭开闲闷闪闯闹阅阔闺");
        COMPONENTS.put("力", "动加务努劫励劲勃勇劣助");
        COMPONENTS.put("刀", "切分创刊划列则刚创删刮刺刻");
        COMPONENTS.put("弓", "张强弹弯弱引弟弦弧弛");
        COMPONENTS.put("大", "天太夫失头夸奇套奥奏奋夺");
        COMPONENTS.put("小", "少尖尘尚尝肖劣雀");
        COMPONENTS.put("水", "泉泰浆永冰求汞淼");
        COMPONENTS.put("白", "的百皇皑皓皖皎");
        COMPONENTS.put("田", "男留番画界略畔畜");
        COMPONENTS.put("广", "店座庭康庆应度库府庙庞废");
        COMPONENTS.put("厂", "原厅历厉压厌厚厘厨厢");
        COMPONENTS.put("尸", "局层屋展属屠履屑");
        COMPONENTS.put("走", "起越超赶趋赵赴");
        COMPONENTS.put("辶", "这进远运还过道达选送通速造遇遍");
        COMPONENTS.put("耳", "闻联职聋聪聚耸耿");
        COMPONENTS.put("页", "顶顺须领题颜额颗颤预顽");
        COMPONENTS.put("风", "飘飒飓飕");
        COMPONENTS.put("米", "粉粒粗精粮糖糕糊粥");
        COMPONENTS.put("酉", "酒醉醒醋酱酝酌酬");
        COMPONENTS.put("革", "鞋靴鞭鞍鞠");
        COMPONENTS.put("骨", "髓骼髅髋");
        COMPONENTS.put("鬼", "魂魄魅魔魁");
        COMPONENTS.put("黑", "默黛黝黯");
        COMPONENTS.put("龙", "龚龛龋");

        strokes("一乙", 1);
        strokes("二十人入八九力刀又乃了", 2);
        strokes("三上下大小山川口土士子女工干千个也飞习马门开天夫无元云木五日中长今分公月风心手水火文方比毛气片牛王", 3);
        strokes("不中之日月木水火土王天开无云风今分公月心手毛气片牛比方文长小山川口子女工干千个也飞习马门", 3);
        strokes("不天开无云风今分公月心手毛气片牛比方文长", 4);
        strokes("中国人大小上下山川口土子女工干千个也飞习马门开天夫无元云木五日中长今分公月风心手水火文方比毛气片牛王不之", 4);
        strokes("他她地在有来时说过为子中大上国个到说们和地一是年得就那要下以生会自着去之过家学对可她里后小么心多天而能好都然没日于起还发成事只作当想看文无开手十用主行方又如前所本见经头面公同三已老从动两长知民样现分将外但身些与高意进把法此月正感无", 5);
        strokes("好好学习天天向上中国人民万岁荣耀手机电脑工作生活朋友老师学生公司地址电话微信支付快递订单价格优惠门店客户产品售后维修库存销售活动折扣免费使用问题方便快速安全喜欢知道觉得可以没有已经还有因为所以但是如果什么怎么为什么哪里多少时候地方东西孩子妈妈爸爸哥哥姐姐弟弟妹妹早上晚上中午下午上午星期生日快乐恭喜欢迎光临帮忙帮助需要想要希望感谢对不起没关系不好意思稍等马上离开回来出去进来", 6);
        strokes("打车飞机火车地铁公交银行医院学校商店超市餐厅酒店天气下雨太阳月亮星星好吃好看好听漂亮聪明努力考试成绩钱包衣服鞋子帽子眼镜书包钥匙充电电池屏幕相机照片视频音乐电影游戏网络软件系统更新安装下载上传保存删除复制粘贴剪切撤销确认取消返回关闭打开关机开机重启设备二维码扫码付款收款转账红包保修换机退货换货发票收据合同签名工资奖金业绩目标计划安排会议培训店长店员同事领导老板员工", 7);
        strokes("明晴晚早春时晨景暑暖暗晒晓映晖普晶智暂暮暴江河湖海清流深浅温凉洗法注活派浪潮湿满港湾渔泪汗油酒汤池沙沉浮林森树枝根松柏梅桃李杏杨柳桥机板村材极构枪柜架校样检吃喝叫喊唱吸吹呼味咬含吐吵听吗呢吧啊呀哦哈", 8);
        strokes("朋服脑脚脸肚肠肝肺腰腿膀臂膝肩背胃肾胆脾胸膜峰岭岩峡岛岸岳崇峻峭崩崖嵌崭嵩你他她们今从众休位住体何作使信倍健像傻傲儒打把抱拉推排挂接控探摸擦摆摇握拳掌指思念想意愿感恩悲愁慧慕慰慈慌懂慢懒愉慨情快忙怕恨悔惜惨慎", 9);
        strokes("话说语请谁谢让记认许论证评识诉词诗诚该详试订计讨训讯她妈姐妹奶姑姨娘婚嫁娶婆媳嫂娇嫩妙字学孩孙孤孔存季孟孜孝地场城坏坐块坚坛坡坦坪培基塔塞填境壁钱银铁铜钟针钉钩铃锁镜键锋锐铸锻灯炎烧烤烟烦热烈煮照燃爆炒炉灶灿烂", 10);
        strokes("玩环球理珠珍现班琴瑟瑞瑕璃破硬研码砖碎碰碗碟磁础碑磊碌眼睡睛看盯盲相省眉盾眨眠睦瞄瞧路跑跳踢踩跟距跨跃跪蹄蹲躁轮转轻载辆辈输辕辖轨轧轩软轰雪雷雾霜露霞零需震霄霉霍霖财货责贵费资贺赁赂贼贿赎赠赢", 11);
        strokes("骑驾验骆驼骄骂驶驻驴骏腾骚鸡鸭鹅鸽鹰鸦鸣鸥鹊鹦鹭鲜鲸鲨鲤鲫鲍鳄鳗鳞蛇蜂蝶蚂蚁蚊蝇蛙蛛蜻蜓螂花草茶菜药荷莲菊萍菇芽苗茂荣获落蓝藏薄笑笔第等答算管箱篇简篮筷签筒箭装袋被裤裙袖袜袍裕裂裹补衬衫袄饭饱饿馆饼饺馒馄饥饮饰饲", 12);
    }
}
