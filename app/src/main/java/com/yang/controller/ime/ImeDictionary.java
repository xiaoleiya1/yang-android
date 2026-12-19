package com.yang.controller.ime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Built-in dictionaries for the YANG IME: pinyin syllables
 * and words (consumed by ImeEngine's segmentor/translator),
 * English word suggestions,
 * stroke-count + component lookup for 手写找字， emoji and
 * default phrases. Deliberately offline and dependency-free;
 * frequency order is the order inside each entry.
 */
final class ImeDictionary {

    private ImeDictionary() {
    }

    static final Map<String, String> PINYIN = new LinkedHashMap<>();

    /** All single syllables (the segmentor's syllable table).
     *  Word keys in PINYIN segment into these; a key that is
     *  itself a syllable may still carry a word candidate
     *  (xian -> 西安）. */
    static final String SYLLABLES =
            "a ai an ang ao ba bai ban bang bao bei ben bi bian biao bie bin bing " +
            "bo bu cai can cang cao ce cen ceng cha chai chan chang chao che chen " +
            "cheng chi chong chou chu chuai chuan chuang chui chun ci cong cou cu " +
            "cun cuo da dai dan dang dao de dei deng di dia dian diao die ding " +
            "dong dou du duan dui dun duo e en er fa fan fang fei fen feng fo fou " +
            "fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan " +
            "guang gui gun guo ha hai han hang hao he hei hen heng hong hou hu " +
            "hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing " +
            "jiong jiu ju juan jue jun ka kai kan kang kao ke ken keng kong kou " +
            "ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng " +
            "li lian liang liao lie lin ling liu lo long lou lu luan lue lun luo " +
            "lv ma mai man mang mao me mei men meng mi mian miao mie min ming mo " +
            "mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie " +
            "nin ning niu nong nou nu nuan nue nuo nv ou pa pai pan pang pao pei " +
            "pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao " +
            "qie qin qing qiong qiu qu quan que qun ran rang rao re ren reng ri " +
            "rong rou ru rua ruan rui run ruo sa sai san sang sao se sen seng sha " +
            "shai shan shang shao she shei shen sheng shi shou shu shua shuai " +
            "shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai " +
            "tan tang tao te teng ti tian tiao tie ting tong tou tu tuan tui tun " +
            "tuo wa wai wan wang wei wen weng wo wu xi xia xian xiang xiao xie " +
            "xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo " +
            "yong you yu yuan yue yun za zai zan zang zao ze zei zen zeng zha " +
            "zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua " +
            "zhuai zhuan zhuang zhui zhun zhuo zi zong zou zu zuan zui zun zuo";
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
            "about", "after", "again", "before", "between", "buy",
            "cheap", "check", "come", "company", "computer",
            "discount", "down", "download", "every", "family",
            "friend", "great", "happy", "help", "home", "important",
            "internet", "know", "later", "learn", "left", "life",
            "little", "look", "love", "money", "morning", "music",
            "need", "never", "new", "night", "now", "open", "people",
            "photo", "place", "play", "price", "problem", "read",
            "really", "right", "school", "see", "send", "shop",
            "small", "sorry", "start", "stop", "study", "system",
            "take", "talk", "tell", "thing", "think", "three",
            "today", "together", "update", "use", "video", "wait",
            "want", "watch", "water", "welcome", "well", "work",
            "world", "write", "year", "young", "battery", "camera",
            "charge", "color", "delivery", "device", "discount",
            "display", "memory", "model", "payment", "repair",
            "screen", "storage", "trade", "upgrade", "warranty",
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

    // Same presets as iOS （门店 + 日常）, one spec both ends.
    static final String[] DEFAULT_PHRASES = {
            "您好，这款现在有优惠，我给您算一下到手价。",
            "有现货，今天就能拿走。",
            "国补需要身份证和云闪付，我帮您操作。",
            "分期免息，首付很低。",
            "以旧换新还能再抵一部分。",
            "我加您微信，把参数和报价发您。",
            "稍等，我帮您查一下库存。",
            "这款续航和快充都很强，日常用足够了。",
            "好的，收到。", "马上到。", "稍等一下。",
            "没问题，包在我身上。", "谢谢！", "辛苦了。",
            "路上注意安全。", "到家跟我说一声。",
    };

    static List<String> englishCandidates(String word) {
        List<String> out = new ArrayList<>();
        if (word == null || word.length() < 2) return out;
        String lower = word.toLowerCase(java.util.Locale.ROOT);
        // 7.1 去重：词表有重复项（about/after 等），
        // 候选只出一条。
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String candidate : EN_WORDS) {
            if (candidate.startsWith(lower)
                    && !candidate.equals(lower)
                    && seen.add(candidate)) {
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
        p("dianyuan", "店员"); p("tongshi", "同事 同时"); p("lingdao", "领导");
        p("laoban", "老板"); p("yuangong", "员工");

        // Expanded common + store vocabulary (6.3).
        p("kaishi", "开始"); p("jieshu", "结束"); p("zhunbei", "准备");
        p("jueding", "决定"); p("xuanze", "选择"); p("gaosu", "告诉");
        p("huida", "回答"); p("jieshao", "介绍"); p("liaojie", "了解");
        p("renwei", "认为"); p("faxian", "发现"); p("chuxian", "出现");
        p("fasheng", "发生"); p("jiejue", "解决"); p("chuli", "处理");
        p("tongzhi", "通知"); p("lianxi", "联系"); p("jiancha", "检查");
        p("ceshi", "测试"); p("changshi", "尝试"); p("jixu", "继续");
        p("tingzhi", "停止"); p("wancheng", "完成"); p("chenggong", "成功");
        p("shibai", "失败"); p("jianchi", "坚持"); p("fangqi", "放弃");
        p("xiangxin", "相信"); p("huaiyi", "怀疑"); p("danxin", "担心");
        p("fangxin", "放心"); p("kaixin", "开心"); p("nanguo", "难过");
        p("shengqi", "生气"); p("jingya", "惊讶"); p("jidong", "激动");
        p("jinzhang", "紧张"); p("qingsong", "轻松"); p("shufu", "舒服");
        p("nanshou", "难受"); p("rensheng", "人生"); p("shehui", "社会");
        p("guojia", "国家"); p("renmin", "人民"); p("zhengfu", "政府");
        p("jingji", "经济"); p("wenhua", "文化"); p("jiaoyu", "教育");
        p("kexue", "科学"); p("jishu", "技术"); p("xinxi", "信息");
        p("shuju", "数据"); p("dianzi", "电子"); p("zhineng", "智能");
        p("yingjian", "硬件"); p("fuwu", "服务"); p("zhiliang", "质量");
        p("biaozhun", "标准"); p("guize", "规则"); p("falv", "法律");
        p("zhengce", "政策"); p("guanli", "管理"); p("yunying", "运营");
        p("shichang", "市场"); p("tuiguang", "推广"); p("xuanchuan", "宣传");
        p("guanggao", "广告"); p("pinpai", "品牌"); p("xingxiang", "形象");
        p("shenghuo", "生活"); p("jiating", "家庭"); p("qinren", "亲人");
        p("fumu", "父母"); p("xiongdi", "兄弟"); p("jiemei", "姐妹");
        p("zhangfu", "丈夫"); p("qizi", "妻子"); p("nvpengyou", "女朋友");
        p("nanpengyou", "男朋友"); p("linju", "邻居"); p("mifan", "米饭");
        p("miantiao", "面条"); p("baozi", "包子"); p("jiaozi", "饺子");
        p("huntun", "馄饨"); p("mantou", "馒头"); p("niurou", "牛肉");
        p("zhurou", "猪肉"); p("jirou", "鸡肉"); p("shucai", "蔬菜");
        p("shuiguo", "水果"); p("pingguo", "苹果"); p("xiangjiao", "香蕉");
        p("xigua", "西瓜"); p("putao", "葡萄"); p("caomei", "草莓");
        p("chengzi", "橙子"); p("niunai", "牛奶"); p("kafei", "咖啡");
        p("naicha", "奶茶"); p("pijiu", "啤酒"); p("baijiu", "白酒");
        p("hongjiu", "红酒"); p("yinliao", "饮料"); p("kuangquanshui", "矿泉水");
        p("bingxiang", "冰箱"); p("kongtiao", "空调"); p("dianshi", "电视");
        p("xiyiji", "洗衣机"); p("weiboliu", "微波炉"); p("dianfanbao", "电饭煲");
        p("reshuiqi", "热水器"); p("jinghuaqi", "净化器"); p("saodiji", "扫地机");
        p("chuanghu", "窗户"); p("fangjian", "房间"); p("keting", "客厅");
        p("woshi", "卧室"); p("chufang", "厨房"); p("weishengjian", "卫生间");
        p("yangtai", "阳台"); p("louti", "楼梯"); p("dianti", "电梯");
        p("cheku", "车库"); p("tingchechang", "停车场"); p("xiaoqu", "小区");
        p("wuye", "物业"); p("fangzu", "房租"); p("fangdai", "房贷");
        p("chedai", "车贷"); p("baoxian", "保险"); p("shebao", "社保");
        p("gongjijin", "公积金"); p("tuixiu", "退休"); p("yanglao", "养老");
        p("yiliao", "医疗"); p("jiankang", "健康"); p("duanlian", "锻炼");
        p("yundong", "运动"); p("paobu", "跑步"); p("youyong", "游泳");
        p("jianshen", "健身"); p("yujia", "瑜伽"); p("lanqiu", "篮球");
        p("zuqiu", "足球"); p("yumaoqiu", "羽毛球"); p("pingpangqiu", "乒乓球");
        p("lvyou", "旅游"); p("jingdian", "景点"); p("menpiao", "门票");
        p("huzhao", "护照"); p("qianzheng", "签证"); p("xingli", "行李");
        p("beibao", "背包"); p("yusan", "雨伞"); p("xingqiyi", "星期一");
        p("xingqier", "星期二"); p("xingqisan", "星期三"); p("xingqisi", "星期四");
        p("xingqiwu", "星期五"); p("xingqiliu", "星期六"); p("xingqitian", "星期天");
        p("zhoumo", "周末"); p("zhongqiu", "中秋"); p("chunjie", "春节");
        p("guoqing", "国庆"); p("yuandan", "元旦"); p("shengdan", "圣诞");
        p("qingrenjie", "情人节"); p("jinianri", "纪念日"); p("jieri", "节日");
        p("jiaqi", "假期"); p("nianjia", "年假"); p("bingjia", "病假");
        p("shijia", "事假"); p("chuchai", "出差"); p("jiaban", "加班");
        p("xiaban", "下班"); p("shangban", "上班"); p("qingtian", "晴天");
        p("yintian", "阴天"); p("xiaxue", "下雪"); p("guafeng", "刮风");
        p("wumai", "雾霾"); p("taifeng", "台风"); p("baoyu", "暴雨");
        p("qiwen", "气温"); p("shidu", "湿度"); p("huawei", "华为");
        p("sanxing", "三星"); p("xiaomi", "小米"); p("yijia", "一加");
        p("hongmi", "红米"); p("pingban", "平板"); p("bijiben", "笔记本");
        p("taishiji", "台式机"); p("yitiji", "一体机"); p("erji", "耳机");
        p("lanya", "蓝牙"); p("yinxiang", "音箱"); p("chongdianqi", "充电器");
        p("chongdianbao", "充电宝"); p("shujuxian", "数据线"); p("baohuke", "保护壳");
        p("ganghuamo", "钢化膜"); p("tiemo", "贴膜"); p("shoujike", "手机壳");
        p("zhijia", "支架"); p("zidiegan", "自拍杆"); p("neicun", "内存");
        p("yunxingneicun", "运行内存"); p("cunchu", "存储"); p("rongliang", "容量");
        p("chuliuqi", "处理器"); p("xianshiqi", "显示器"); p("fenbianlv", "分辨率");
        p("shuaxinlv", "刷新率"); p("liangdu", "亮度"); p("secai", "色彩");
        p("xiangsu", "像素"); p("shexiangtou", "摄像头"); p("guangjiao", "广角");
        p("changjiao", "长焦"); p("weiju", "微距"); p("yejing", "夜景");
        p("fangdou", "防抖"); p("kuaisuchongdian", "快速充电"); p("wuxianchongdian", "无线充电");
        p("dianchirongliang", "电池容量"); p("xuhang", "续航"); p("sanre", "散热");
        p("fangshui", "防水"); p("fangchen", "防尘"); p("kangshuai", "抗摔");
        p("zhiwen", "指纹"); p("mianburenshi", "面部识别"); p("yuyinzhushou", "语音助手");
        p("caozuoxitong", "操作系统"); p("yingyong", "应用"); p("yingyongshangdian", "应用商店");
        p("zhuomian", "桌面"); p("zhuti", "主题"); p("bizhi", "壁纸");
        p("lingsheng", "铃声"); p("tongzhilan", "通知栏"); p("zhuangtailan", "状态栏");
        p("xiala", "下拉"); p("shanghua", "上滑"); p("dianji", "点击");
        p("changan", "长按"); p("shuangji", "双击"); p("shuangpin", "双拼"); p("wubi", "五笔"); p("suofang", "缩放");
        p("jietu", "截图"); p("luping", "录屏"); p("fenping", "分屏");
        p("xiaochuang", "小窗"); p("xuanfuchuang", "悬浮窗"); p("houtai", "后台");
        p("qingtai", "前台"); p("kaiguan", "开关"); p("shezhi", "设置");
        p("zhanghao", "账号"); p("mima", "密码"); p("yanzhengma", "验证码");
        p("denglu", "登录"); p("tuichu", "退出"); p("zhuce", "注册");
        p("bangding", "绑定"); p("jiebang", "解绑"); p("shimingrenzheng", "实名认证");
        p("renzheng", "认证"); p("shenfenzheng", "身份证"); p("yinhangka", "银行卡");
        p("xinyongka", "信用卡"); p("jiejika", "借记卡"); p("huabei", "花呗");
        p("jiebei", "借呗"); p("baitiao", "白条"); p("fenqi", "分期");
        p("mianxi", "免息"); p("shouxufei", "手续费"); p("lixi", "利息");
        p("huankuan", "还款"); p("daikuan", "贷款"); p("edu", "额度");
        p("xinyong", "信用"); p("zhengxin", "征信"); p("dianmian", "店面");
        p("guitai", "柜台"); p("huojia", "货架"); p("zhanshiji", "展示机");
        p("yangji", "样机"); p("xinji", "新机"); p("ershouji", "二手手机");
        p("fanxinji", "翻新机"); p("quehuo", "缺货"); p("youhuo", "有货");
        p("xianhuo", "现货"); p("yuding", "预订 预定"); p("dingjin", "定金");
        p("weikuan", "尾款"); p("quankuan", "全款"); p("shoufu", "首付");
        p("yuegong", "月供"); p("yuanjia", "原价"); p("xianjia", "现价");
        p("huodongjia", "活动价"); p("neibujia", "内部价"); p("pijia", "批发价");
        p("lingshoujia", "零售价"); p("chengbenjia", "成本价"); p("zuidijia", "最低价");
        p("zuigaojia", "最高价"); p("dijia", "低价"); p("gaojia", "高价");
        p("pianyi", "便宜"); p("huasuan", "划算"); p("shihui", "实惠");
        p("xingjiabi", "性价比"); p("youhuijuan", "优惠券"); p("daijinjuan", "代金券");
        p("dazhe", "打折"); p("manjian", "满减"); p("fanxian", "返现");
        p("zengpin", "赠品"); p("zengsong", "赠送"); p("libao", "礼包");
        p("lihe", "礼盒"); p("choujiang", "抽奖"); p("zhongjiang", "中奖");
        p("miaosha", "秒杀"); p("tuangou", "团购"); p("pindan", "拼单");
        p("kanjia", "砍价"); p("yijiuhuanxin", "以旧换新"); p("huishou", "回收");
        p("gujia", "估价"); p("zhihuan", "置换"); p("butie", "补贴");
        p("guobu", "国补"); p("zhengfubutie", "政府补贴"); p("xiaofei", "消费");
        p("xiaofeijuan", "消费券"); p("yanbao", "延保"); p("suipingxian", "碎屏险");
        p("yiwaisunhuai", "意外损坏"); p("jianxiu", "检修"); p("genghuan", "更换");
        p("peijian", "配件"); p("yuanzhuang", "原装"); p("feiyuanzhuang", "非原装");
        p("shouhoufuwu", "售后服务"); p("fuwuzhongxin", "服务中心"); p("weixiudian", "维修店");
        p("baoxiuqi", "保修期"); p("sanbao", "三包"); p("weixiufei", "维修费");
        p("renggongfei", "人工费"); p("cailiaofei", "材料费"); p("jiancefei", "检测费");
        p("shangmen", "上门"); p("youji", "邮寄"); p("shunfeng", "顺丰");
        p("jingdong", "京东"); p("taobao", "淘宝"); p("pinduoduo", "拼多多");
        p("meituan", "美团"); p("douyin", "抖音"); p("kuaishou", "快手");
        p("xiaohongshu", "小红书"); p("weibo", "微博"); p("zhihu", "知乎");
        p("manmankan", "慢慢看"); p("suibiankan", "随便看"); p("tiyan", "体验");
        p("duibi", "对比"); p("tuijian", "推荐"); p("jianyi", "建议");
        p("kaolv", "考虑"); p("dinggou", "订购"); p("xiadan", "下单");
        p("tuiding", "退订"); p("shouhuo", "收货"); p("fahuo", "发货");
        p("songhuo", "送货"); p("tiaoshi", "调试"); p("shuoming", "说明");
        p("shuomingshu", "说明书"); p("baozhuang", "包装"); p("hezi", "盒子");
        p("dianzifapiao", "电子发票"); p("zhizhifapiao", "纸质发票"); p("taitou", "抬头");
        p("shuihao", "税号"); p("xiaoliang", "销量"); p("xiaoshouliang", "销售量");
        p("yingyee", "营业额"); p("lirun", "利润"); p("maoli", "毛利");
        p("jinglirun", "净利润"); p("chengben", "成本"); p("feiyong", "费用");
        p("zudian", "租金"); p("shuidianfei", "水电费"); p("jixiao", "绩效");
        p("kaohe", "考核"); p("paixu", "排序"); p("paiming", "排名");
        p("diyi", "第一"); p("dier", "第二"); p("disan", "第三");
        p("zuigao", "最高"); p("zuidi", "最低"); p("pingjun", "平均");
        p("zongji", "总计"); p("heji", "合计"); p("xiaoji", "小计");
        p("shuliang", "数量"); p("danjia", "单价"); p("zongjia", "总价");
        p("zongshu", "总数"); p("baifenbi", "百分比"); p("zengzhang", "增长");
        p("xiajiang", "下降"); p("tongbi", "同比"); p("huanbi", "环比");
        p("feichang", "非常"); p("tebie", "特别"); p("youqi", "尤其");
        p("jiben", "基本"); p("dagai", "大概"); p("keneng", "可能");
        p("yiding", "一定"); p("kenengxing", "可能性"); p("biran", "必然");
        p("dangran", "当然"); p("guoran", "果然"); p("juran", "居然");
        p("faner", "反而"); p("erqie", "而且"); p("bingqie", "并且");
        p("huozhe", "或者"); p("haishi", "还是"); p("yaome", "要么");
        p("buran", "不然"); p("fanzhi", "反之"); p("zongzhi", "总之");
        p("biru", "比如"); p("liru", "例如"); p("shouxian", "首先");
        p("qici", "其次"); p("zuihou", "最后"); p("ranhou", "然后");
        p("jiezhe", "接着"); p("lingwai", "另外"); p("chule", "除了");
        p("guanyu", "关于"); p("duiyu", "对于"); p("genju", "根据");
        p("tongguo", "通过"); p("jiran", "既然"); p("suiran", "虽然");
        p("buguo", "不过"); p("raner", "然而"); p("jishi", "即使");
        p("wulun", "无论"); p("buguan", "不管"); p("zhiyao", "只要");
        p("zhiyou", "只有"); p("caineng", "才能"); p("gengjia", "更加");
        p("yuelaiyue", "越来越"); p("chabuduo", "差不多"); p("chadian", "差点");
        p("jihu", "几乎"); p("wanquan", "完全"); p("quanbu", "全部");
        p("suoyou", "所有"); p("renhe", "任何"); p("meige", "每个");
        p("gezhong", "各种"); p("mouge", "某个"); p("qita", "其他");
        p("lingyige", "另一个"); p("kanjian", "看见"); p("tingjian", "听见");
        p("ganjue", "感觉"); p("renshi", "认识"); p("jide", "记得");
        p("wangji", "忘记"); p("xiangqi", "想起"); p("huixiang", "回想");
        p("sikao", "思考"); p("yanjiu", "研究"); p("fenxi", "分析");
        p("pandan", "判断"); p("pinggu", "评估"); p("yuce", "预测");
        p("zhixing", "执行"); p("luoshi", "落实"); p("tuijin", "推进");
        p("jiaofu", "交付"); p("tijiao", "提交"); p("shenhe", "审核");
        p("shenpi", "审批"); p("jujue", "拒绝"); p("jieshou", "接受");
        p("tongyi", "同意"); p("fandui", "反对"); p("zhichi", "支持");
        p("peihe", "配合"); p("xiezuo", "协作"); p("goutong", "沟通");
        p("jiaoliu", "交流"); p("taolun", "讨论"); p("shangliang", "商量");
        p("xieshang", "协商"); p("tanpan", "谈判"); p("qianyue", "签约");
        p("xieyi", "协议"); p("tiaokuan", "条款"); p("yiwu", "义务 义乌");
        p("quanli", "权利"); p("zeren", "责任"); p("fengxian", "风险");
        p("sunshi", "损失"); p("peichang", "赔偿"); p("buchang", "补偿");
        p("jiangli", "奖励"); p("chufa", "处罚"); p("biaoyang", "表扬");
        p("piping", "批评"); p("zhongyao", "重要"); p("guanjian", "关键");
        p("hexin", "核心"); p("zhuyao", "主要"); p("ciyao", "次要");
        p("putong", "普通"); p("teshu", "特殊"); p("yiban", "一般");
        p("changjian", "常见"); p("hanjian", "罕见"); p("xinying", "新颖");
        p("chuantong", "传统"); p("xiandai", "现代"); p("gaoji", "高级");
        p("diji", "低级"); p("jiandan", "简单"); p("fuza", "复杂");
        p("rongyi", "容易"); p("kunnan", "困难"); p("qingyi", "轻易");
        p("weixian", "危险"); p("shushi", "舒适"); p("ganjing", "干净");
        p("zhengjie", "整洁"); p("anjing", "安静"); p("renao", "热闹");
        p("lengqing", "冷清"); p("fanhua", "繁华"); p("pianpi", "偏僻");
        p("mafan", "麻烦"); p("shengshi", "省事"); p("feishi", "费事");
        p("zhunshi", "准时"); p("chidao", "迟到"); p("tiqian", "提前");
        p("tuichi", "推迟"); p("yanqi", "延期"); p("linshi", "临时");
        p("changqi", "长期"); p("duanqi", "短期"); p("yongjiu", "永久");
        p("zhanshi", "暂时"); p("yongyuan", "永远"); p("cengjing", "曾经");
        p("jianglai", "将来"); p("weilai", "未来"); p("guoqu", "过去");
        p("beijing", "北京"); p("shanghai", "上海"); p("guangzhou", "广州");
        p("shenzhen", "深圳"); p("hangzhou", "杭州"); p("nanjing", "南京");
        p("chengdu", "成都"); p("chongqing", "重庆"); p("wuhan", "武汉");
        p("suzhou", "苏州"); p("tianjin", "天津"); p("qingdao", "青岛");
        p("dalian", "大连"); p("xiamen", "厦门"); p("fuzhou", "福州");
        p("jinan", "济南"); p("zhengzhou", "郑州"); p("changsha", "长沙");
        p("hefei", "合肥"); p("kunming", "昆明"); p("guiyang", "贵阳");
        p("nanning", "南宁"); p("haikou", "海口"); p("sanya", "三亚");
        p("haerbin", "哈尔滨"); p("changchun", "长春"); p("shenyang", "沈阳");
        p("shijiazhuang", "石家庄"); p("taiyuan", "太原"); p("lanzhou", "兰州");
        p("wulumuqi", "乌鲁木齐"); p("huhehaote", "呼和浩特"); p("yinchuan", "银川");
        p("xining", "西宁"); p("lasa", "拉萨"); p("nanchang", "南昌");
        p("wuxi", "无锡"); p("ningbo", "宁波"); p("wenzhou", "温州");
        p("foshan", "佛山"); p("dongguan", "东莞"); p("zhuhai", "珠海");
        p("zhongshan", "中山"); p("huizhou", "惠州"); p("jiaxing", "嘉兴");
        p("shaoxing", "绍兴"); p("jinhua", "金华"); p("linyi", "临沂");
        p("weifang", "潍坊"); p("yantai", "烟台"); p("luoyang", "洛阳");
        p("tangshan", "唐山"); p("baoding", "保定"); p("langfang", "廊坊");
        p("qinhuangdao", "秦皇岛"); p("handan", "邯郸"); p("cangzhou", "沧州");
        p("hengshui", "衡水"); p("xingtai", "邢台"); p("zhangjiakou", "张家口");
        p("chengde", "承德"); p("woyao", "我要"); p("niyao", "你要");
        p("woxiang", "我想"); p("woqu", "我去"); p("niqu", "你去");
        p("wolai", "我来"); p("nilai", "你来"); p("wokan", "我看");
        p("nikan", "你看"); p("haode", "好的"); p("haoba", "好吧");
        p("meiwenti", "没问题"); p("youwenti", "有问题"); p("zenmeban", "怎么办");
        p("shenmeshihou", "什么时候"); p("duoshaoqian", "多少钱"); p("zenmemai", "怎么卖");
        p("nalimai", "哪里卖"); p("youmeiyou", "有没有"); p("shibushi", "是不是");
        p("duibudui", "对不对"); p("haobuhao", "好不好"); p("keyima", "可以吗");
        p("xingbuxing", "行不行"); p("zhidaole", "知道了"); p("mingbaile", "明白了");
        p("tingdongle", "听懂了"); p("kandongle", "看懂了"); p("xuehuile", "学会了");
        p("maidaole", "买到了"); p("shoudaole", "收到了"); p("fageini", "发给你");
        p("geiwo", "给我"); p("bangwo", "帮我"); p("dengyixia", "等一下");
        p("shaodengyixia", "稍等一下"); p("mashangjiulai", "马上就来"); p("woxianzoule", "我先走了");
        p("huitouliao", "回头聊"); p("wanan", "晚安"); p("zaoan", "早安");
        p("wuan", "午安"); p("zaijian", "再见"); p("huijian", "回见");
        p("baozhong", "保重"); p("jiayou", "加油"); p("xinkule", "辛苦了");
        p("mafannile", "麻烦你了"); p("bukeqi", "不客气"); p("meishi", "没事");
        p("meishier", "没事儿"); p("zhendema", "真的吗"); p("zhende", "真的");
        p("jiade", "假的"); p("haoxiang", "好像"); p("kending", "肯定");
        p("dangranle", "当然了"); p("nvhai", "女孩"); p("nanhai", "男孩");
        p("lvse", "绿色"); p("lvdeng", "绿灯"); p("hongdeng", "红灯");
        p("huangdeng", "黄灯"); p("banmaxian", "斑马线"); p("honglvdeng", "红绿灯");

        p("huijia", "回家"); p("chifan", "吃饭"); p("heshui", "喝水");
        p("shuijiao", "睡觉"); p("qichuang", "起床"); p("shangxue", "上学");
        p("fangxue", "放学"); p("chumen", "出门"); p("jinmen", "进门");
        p("kaiche", "开车"); p("zuoche", "坐车"); p("zoulu", "走路");
        p("sanbu", "散步"); p("guangjie", "逛街"); p("maicai", "买菜");
        p("zuofan", "做饭"); p("xiyifu", "洗衣服"); p("saodi", "扫地");
        p("tuodi", "拖地"); p("shoushi", "收拾"); p("zhengli", "整理");
        p("huazhuang", "化妆"); p("xizao", "洗澡"); p("shuaya", "刷牙");
        p("xilian", "洗脸"); p("xitou", "洗头"); p("lifa", "理发");
        p("kanbing", "看病"); p("chiyao", "吃药"); p("zhuyuan", "住院");
        p("chuyuan", "出院"); p("yiqi", "一起"); p("yikuai", "一块");
        p("yixie", "一些"); p("yidian", "一点"); p("yixia", "一下");
        p("yihui", "一会"); p("yihuir", "一会儿"); p("zhege", "这个");
        p("nage", "那个"); p("zhexie", "这些"); p("naxie", "那些");
        p("zheli", "这里"); p("nalier", "哪儿");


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
        p("ce", "测 侧 策 册 厕"); p("cen", "岑"); p("ceng", "层 曾 蹭"); p("cha", "查 茶 差 插 察 叉");
        p("chai", "拆 柴 差"); p("chan", "产 颤 缠 铲 阐"); p("chang", "长 场 常 唱 厂 尝 肠");
        p("chao", "超 朝 潮 抄 炒 吵"); p("che", "车 撤 彻 扯"); p("chen", "陈 沉 晨 尘 臣 趁");
        p("cheng", "成 城 程 称 乘 承 诚 橙"); p("chi", "吃 持 迟 尺 齿 池 赤 翅");
        p("chong", "重 冲 充 虫 崇 宠"); p("chou", "抽 愁 仇 丑 臭 筹");
        p("chu", "出 处 除 初 触 储 厨 础"); p("chuai", "揣 踹"); p("chuan", "传 穿 船 川 串 喘");
        p("chuang", "创 床 窗 闯 疮"); p("chui", "吹 垂 锤"); p("chun", "春 纯 唇 蠢");
        p("ci", "次 此 词 刺 辞 磁 慈"); p("cong", "从 丛 匆 聪 葱");
        p("cou", "凑"); p("cu", "粗 促 醋 簇"); p("cun", "存 村 寸");
        p("cuo", "错 措 搓 挫"); p("da", "大 打 答 达 搭"); p("dai", "代 带 待 袋 戴 贷 呆");
        p("dan", "但 单 担 淡 蛋 弹 胆 丹"); p("dang", "当 党 档 挡 荡");
        p("dao", "到 道 倒 刀 导 岛 盗 稻"); p("de", "的 得 德 地");
        p("dei", "得"); p("deng", "等 灯 登 邓 瞪 凳"); p("di", "地 第 低 底 弟 递 滴 敌 迪");
        p("dia", "嗲"); p("dian", "点 电 店 典 垫 殿 颠"); p("diao", "调 掉 吊 雕 钓 刁");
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
        p("liu", "六 流 留 刘 柳 溜 硫 瘤"); p("lo", "咯"); p("long", "龙 隆 笼 聋 拢 陇");
        p("lou", "楼 漏 搂 陋 篓"); p("lu", "路 录 陆 露 鹿 卢 炉 卤 鲁 碌");
        p("lv", "绿 律 旅 吕 屡 滤 铝"); p("luan", "乱 卵 峦 孪");
        p("lue", "略 掠"); p("lun", "论 轮 伦 沦"); p("luo", "落 罗 络 骆 萝 锣 逻 裸");
        p("ma", "吗 妈 马 麻 骂 码 抹 玛"); p("mai", "买 卖 麦 迈 脉 埋 霾");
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
        p("rua", "挼"); p("ruan", "软 阮"); p("rui", "瑞 睿 芮 蕊 锐"); p("run", "润 闰");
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
        p("xia", "下 夏 虾 吓 峡 霞 瞎 侠 辖"); p("xian", "先 线 现 限 险 鲜 县 显 献 仙 弦 嫌 咸 贤 纤 宪 陷 羡 西安");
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
        p("zhao", "找 照 招 赵 朝 召 兆 沼 昭 罩 肇"); p("zhe", "这 者 折 哲 遮 蔗 辙 浙 辄"); p("zhei", "这");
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

        // 7.0 常用词优先扩充（日常+门店）
        p("woxiangmai", "我想买");
        p("maishouji", "买手机");
        p("rongyaoshouji", "荣耀手机");
        p("youhuojia", "优惠价");
        p("daodian", "到店");
        p("zhenji", "真机");
        p("jiujishouji", "旧手机");
        p("lingqu", "领取");
        p("banli", "办理");
        p("shenfen", "身份证");
        p("jiedai", "接待");
        p("daogou", "导购");
        p("menmian", "门面");
        p("yingye", "营业");
        p("yingyeshijian", "营业时间");
        p("kaimen", "开门");
        p("guanmen", "关门");
        p("xiuxi", "休息");
        p("hecha", "喝茶");
        p("daoliao", "到了");
        p("zailu", "在路");
        p("mashangdao", "马上到");
        p("wozai", "我在");
        p("nilaile", "你来了");
        p("keyide", "可以的");
        p("fangxinba", "放心吧");
        p("geinin", "给您");
        p("bangnin", "帮您");
        p("chaxun", "查询");
        p("chakucun", "查库存");
        p("shouhuan", "手环");
        p("shoubiao", "手表");
        p("yunxing", "运行");
        p("xitonggengxin", "系统更新");
        p("wanggou", "网购");
        p("jidian", "几点");
        p("jintianjidian", "今天几点");
        p("zenmezou", "怎么走");
        p("zainali", "在哪里");
        p("yige", "一个");
        p("liangge", "两个");
        p("sange", "三个");
        p("zuijin", "最近");
        p("zuijia", "最佳");
        p("zuihao", "最好");
        p("zuiyouhui", "最优惠");
        p("pianyidian", "便宜点");
        p("guile", "贵了");
        p("haigui", "还贵");
        p("meihuo", "没货");
        p("duanhuo", "断货");
        p("buhuo", "补货");
        p("daohuo", "到货");
        p("yuyue", "预约");
        p("quhuo", "取货");
        p("ziti", "自提");
        p("baoyou", "包邮");
        p("mianyou", "免邮");
        p("tuihuanhuo", "退换货");
        p("suipingbao", "碎屏保");
        p("fuwufei", "服务费");
        p("shoufukuan", "首付款");
        p("jiekou", "接口");
        p("shuangka", "双卡");
        p("wangluo4g", "网络");
        p("xinhao", "信号");
        p("liuliang", "流量");
        p("taocan", "套餐");
        p("huafei", "话费");
        p("chongzhi", "充值");
        p("banka", "办卡");
        p("zhuanyi", "转移");
        p("daochu", "导出");
        p("daoru", "导入");
        p("beifen", "备份");
        p("huifu", "恢复");
        p("chuchang", "出厂");
        p("huifuchuchang", "恢复出厂");
        p("zhimian", "指纹");
        p("renlian", "人脸");
        p("jiesuo", "解锁");
        p("suoping", "锁屏");
        p("liangping", "亮屏");
        p("anping", "暗屏");
        p("heiping", "黑屏");
        p("huaping", "花屏");
        p("suiping", "碎屏");
        p("huanping", "换屏");
        p("huanchi", "换电池");
        p("qinghui", "清灰");
        p("songxiu", "送修");
        p("quji", "取机");
        p("lingji", "领机");
        p("yanshou", "验收");
        p("qianshou", "签收");
        p("hedui", "核对");
        p("dengji", "登记");
        p("luru", "录入");
        p("daobiao", "导表");
        p("ribao", "日报");
        p("zhoubao", "周报");
        p("yuebao", "月报");
        p("tongji", "统计");
        p("chengjiao", "成交");
        p("kaidan", "开单");
        p("shoudan", "收单");
        p("jiezhang", "结账");
        p("duizhang", "对账");
        p("pandian", "盘点");

        // 7.1 高频日常+门店补词（短句整词优先）
        p("yitai", "一台"); p("yibu", "一部");
        p("zhekuan", "这款"); p("nakuan", "那款");
        p("daoshoujia", "到手价"); p("yunshanfu", "云闪付");
        p("kuaichong", "快充"); p("shanchong", "闪充");
        p("chaochong", "超充"); p("qijian", "旗舰");
        p("qijianji", "旗舰机"); p("yingxiang", "影像");
        p("huyan", "护眼"); p("zhedieping", "折叠屏");
        p("paishe", "拍摄"); p("shoukuanma", "收款码");
        p("fukuanma", "付款码"); p("huifang", "回访");
        p("genjin", "跟进"); p("chengjiaojia", "成交价");
        p("luodijia", "落地价"); p("mianxifenqi", "免息分期");
        p("huishoujia", "回收价"); p("guobuhou", "国补后");
        p("butiehou", "补贴后"); p("youhuihou", "优惠后");
        p("diaohuo", "调货"); p("nahuo", "拿货");
        p("daoshuju", "导数据"); p("tongxunlu", "通讯录");
        p("lianxiren", "联系人"); p("duanxin", "短信");
        p("waimai", "外卖"); p("qukuaidi", "取快递");
        p("jikuaidi", "寄快递"); p("daojia", "到家");
        p("shunbian", "顺便"); p("xiexienin", "谢谢您");
        p("ninhao", "您好"); p("qingwen", "请问");
        p("qumai", "去买"); p("maigeiwo", "卖给我");
        p("kankan", "看看"); p("shishi", "试试");
        p("xiangxiang", "想想"); p("dengdeng", "等等");
        p("manmanlai", "慢慢来"); p("bieji", "别急");
        p("baozheng", "保证");
        p("genninshuo", "跟您说"); p("shishihua", "实话");
        p("zuipianyi", "最便宜"); p("shengqian", "省钱");
        p("huasuanma", "划算吗"); p("zhidemai", "值得买");
        p("tijian", "体检"); p("dianchijiankang", "电池健康");
        p("jiankangdu", "健康度"); p("neicunzuhe", "内存组合");
        p("peise", "配色"); p("yanse", "颜色");
        p("heise", "黑色"); p("baise", "白色");
        p("lanse", "蓝色"); p("zise", "紫色");
        p("jinse", "金色"); p("yinse", "银色");
        p("huise", "灰色"); p("fense", "粉色");
        p("qingse", "青色"); p("chengse", "橙色");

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
