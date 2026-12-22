#!/usr/bin/env python3
"""
听写输入法 v1.0.21 百度级离线中文词库与上下文联想库构建脚本（仅在 GitHub Actions 打包阶段运行）：
1. 全面收录现代中文基础词库（8105 标准汉字 + base + ext + tencent + others）：
   覆盖日常生活、聊天口语、网络用语、常用成语、中国地名、常见人名与主流领域词汇（32 万词条）
2. 剔除古籍生僻字、化学药剂名、机构公司后缀与古代官职噪声
3. 建立三索引只读 SQLite `pinyin.db`（idx_full_py / idx_initials / idx_word）+ 音节列 `py_spaced`
4. 建立双表上下文联想库 `predict.db`：
   - `bigrams`（75 万条 1-4 字上下文转移 + 真实聊天自然续写）
   - `trigrams`（16 万条 2 词上下文三元预测，精准适配连续语境）
"""

import collections
import os
import re
import shutil
import sqlite3
import subprocess

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
ASSETS_DIR = os.path.join(ROOT_DIR, "app", "src", "main", "assets")
TMP_REPO = os.environ.get("RIME_ICE_DIR", "/tmp/rime-ice")

CJK_RE = re.compile(r"^[\u4e00-\u9fff]+$")

MAX_PINYIN_ENTRIES = 320000
MAX_PREDICT_PER_PREV = 52
MAX_PREDICT_TOTAL = 750000
MAX_TRIGRAM_PER_KEY = 20
MAX_TRIGRAM_TOTAL = 160000

NON_DAILY_RE = re.compile(
    r"(有限公司|股份公司|股份有限公司|集团有限公司|有限责任公司|人民政府|委员会|管理局|"
    r"自治区|自治州|自治县|办事处|居委会|村委会|检察院|电视台|广播电台|出版社|"
    r"研究所|研究院|设计院|科技园|工业园|开发区|保税区|示范区|试验区|"
    r"盐酸|硫酸|碳酸|硝酸|磷酸|氯化|氧化|氢氧|乙烯|丙烯|丁烷|丙烷|苯酚|甲醛|乙醛|"
    r"注射液|口服液|颗粒剂|片剂|胶囊剂|滴眼液|软膏剂|气雾剂|综合征|并发症|冠状动脉|"
    r"太监|丞相|宰相|朝廷|御史|节度使|知府|知县|巡抚|总督|翰林|尚书省|中书省|军机处|"
    r"之乎者也|焉哉|兮$|矣$|乎$|哉$|焉$|欤$)"
)

# 现代高频聊天短语、简拼热词、网络热词、成语与生活核心词显式提权
CHAT_HIGH_FREQ_BOOST = [
    # --- 核心简拼与高频聊天短句 (ZML / BZD / WSM / NZD / NZJ / NZN / ZMH...) ---
    ("怎么了", "zen me le"), ("怎么啦", "zen me la"), ("怎么回事", "zen me hui shi"),
    ("怎么突然这样", "zen me tu ran zhe yang"), ("发生什么事情了", "fa sheng shen me shi qing le"),
    ("你怎么了", "ni zen me le"), ("肿么了", "zhong me le"), ("怎么样", "zen me yang"),
    ("怎么办", "zen me ban"), ("怎么弄", "zen me nong"), ("怎么走", "zen me zou"),

    ("不知道", "bu zhi dao"), ("不知道啊", "bu zhi dao a"), ("不知道呢", "bu zhi dao ne"),
    ("不知道怎么说", "bu zhi dao zen me shuo"), ("不知道怎么办", "bu zhi dao zen me ban"),
    ("不知道去哪", "bu zhi dao qu na"), ("不清楚", "bu qing chu"), ("不确定", "bu que ding"),

    ("为什么", "wei shen me"), ("为什么呢", "wei shen me ne"), ("为什么这样", "wei shen me zhe yang"),
    ("为什么呀", "wei shen me ya"), ("为什么不说话", "wei shen me bu shuo hua"),
    ("为什么不行", "wei shen me bu xing"), ("为啥", "wei sha"), ("为啥呀", "wei sha ya"),

    ("你知道", "ni zhi dao"), ("你自己", "ni zi ji"), ("你在哪", "ni zai na"),
    ("你在哪里", "ni zai na li"), ("你在干嘛", "ni zai gan ma"), ("你觉得呢", "ni jue de ne"),
    ("你看看", "ni kan kan"), ("你先忙", "ni xian mang"), ("你忙吧", "ni mang ba"),
    ("你真棒", "ni zhen bang"), ("你真好", "ni zhen hao"), ("你别着急", "ni bie zhao ji"),

    # --- ZH / ZD 高频聊天双字词 ---
    ("之后", "zhi hou"), ("最后", "zui hou"), ("正好", "zheng hao"), ("最好", "zui hao"),
    ("真好", "zhen hao"), ("账号", "zhang hao"), ("招呼", "zhao hu"), ("找回", "zhao hui"),
    ("只好", "zhi hao"), ("做好", "zuo hao"), ("总会", "zong hui"), ("真话", "zhen hua"),
    ("祝贺", "zhu he"), ("自豪", "zi hao"), ("中华", "zhong hua"), ("综合", "zong he"),
    ("组合", "zu he"), ("智慧", "zhi hui"), ("指挥", "zhi hui"), ("转化", "zhuan hua"),
    ("整合", "zheng he"), ("震撼", "zhen han"), ("追回", "zhui hui"), ("召回", "zhao hui"),
    ("走红", "zou hong"), ("整活", "zheng huo"), ("早回", "zao hui"), ("在乎", "zai hu"),

    ("知道", "zhi dao"), ("真的", "zhen de"), ("找到", "zhao dao"), ("早点", "zao dian"),
    ("值得", "zhi de"), ("重点", "zhong dian"), ("自动", "zi dong"), ("最大", "zui da"),
    ("最低", "zui di"), ("账单", "zhang dan"), ("指定", "zhi ding"), ("针对", "zhen dui"),
    ("指导", "zhi dao"), ("制度", "zhi du"), ("字典", "zi dian"), ("坐等", "zuo deng"),
    ("终点", "zhong dian"), ("自带", "zi dai"), ("直达", "zhi da"), ("主打", "zhu da"),
    ("站点", "zhan dian"), ("注定", "zhu ding"), ("中断", "zhong duan"), ("周到", "zhou dao"),

    # --- 常用打字与编辑词 ---
    ("打字", "da zi"), ("输入法", "shu ru fa"), ("语音", "yu yin"), ("识别", "shi bie"),
    ("语音识别", "yu yin shi bie"), ("文字", "wen zi"), ("词语", "ci yu"), ("表情", "biao qing"),
    ("删除", "shan chu"), ("删掉", "shan diao"), ("删了", "shan le"), ("复制", "fu zhi"),
    ("粘贴", "zhan tie"), ("剪切", "jian qie"), ("全选", "quan xuan"), ("取消", "qu xiao"),
    ("确定", "que ding"), ("剪贴板", "jian tie ban"), ("翻译", "fan yi"), ("光标", "guang biao"),
    ("搜索", "sou suo"), ("电子", "dian zi"), ("地址", "di zhi"), ("独自", "du zi"),
    ("肚子", "du zi"), ("点子", "dian zi"), ("段子", "duan zi"), ("袋子", "dai zi"), ("大字", "da zi"),

    # --- 网络热词与现代口语 ---
    ("破防", "po fang"), ("破防了", "po fang le"), ("离谱", "li pu"), ("太离谱了", "tai li pu le"),
    ("绝绝子", "jue jue zi"), ("绝了", "jue le"), ("内卷", "nei juan"), ("躺平", "tang ping"),
    ("摆烂", "bai lan"), ("社恐", "she kong"), ("社牛", "she niu"), ("打卡", "da ka"),
    ("种草", "zhong cao"), ("拔草", "ba cao"), ("安利", "an li"), ("上头", "shang tou"),
    ("下头", "xia tou"), ("真香", "zhen xiang"), ("吃瓜", "chi gua"), ("显眼包", "xian yan bao"),
    ("搭子", "da zi"), ("饭搭子", "fan da zi"), ("情绪价值", "qing xu jia zhi"),
    ("松弛感", "song chi gan"), ("硬控", "ying kong"), ("绷不住了", "beng bu zhu le"),
    ("笑死我了", "xiao si wo le"), ("笑不活了", "xiao bu huo le"), ("无语了", "wu yu le"),
    ("服了", "fu le"), ("栓Q", "shuan q"), ("拿捏", "na nie"), ("格局", "ge ju"),
    ("格局打开", "ge ju da kai"), ("双向奔赴", "shuang xiang ben fu"), ("纯爱", "chun ai"),
    ("恋爱脑", "lian ai nao"), ("打工", "da gong"), ("打工人", "da gong ren"),
    ("牛马", "niu ma"), ("摸鱼", "mo yu"), ("划水", "hua shui"), ("带薪摸鱼", "dai xin mo yu"),
    ("避雷", "bi lei"), ("踩雷", "cai lei"), ("翻车", "fan che"), ("出片", "chu pian"),

    # --- 高频成语 ---
    ("一帆风顺", "yi fan feng shun"), ("心想事成", "xin xiang shi cheng"),
    ("万事如意", "wan shi ru yi"), ("身体健康", "shen ti jian kang"),
    ("平安喜乐", "ping an xi le"), ("莫名其妙", "mo ming qi miao"),
    ("不知所措", "bu zhi suo cuo"), ("无可奈何", "wu ke nai he"),
    ("顺其自然", "shun qi zi ran"), ("实事求是", "shi shi qiu shi"),
    ("脚踏实地", "jiao ta shi di"), ("坚持不懈", "jian chi bu xie"),
    ("不可思议", "bu ke si yi"), ("一模一样", "yi mo yi yang"),
    ("理所当然", "li suo dang ran"), ("一举两得", "yi ju liang de"),
    ("半途而废", "ban tu er fei"), ("雪中送炭", "xue zhong song tan"),
    ("锦上添花", "jin shang tian hua"), ("画蛇添足", "hua she tian zu"),
    ("迫不及待", "po bu ji dai"), ("随心所欲", "sui xin suo yu"),
    ("小心翼翼", "xiao xin yi yi"), ("一如既往", "yi ru ji wang"),
    ("突如其来", "tu ru qi lai"), ("应有尽有", "ying you jin you"),

    # --- 家庭亲友、生活吃喝、交通出行、购物快递、工作学习、健康天气 ---
    ("爸妈", "ba ma"), ("老爸", "lao ba"), ("老妈", "lao ma"), ("爸爸", "ba ba"),
    ("妈妈", "ma ma"), ("爷爷", "ye ye"), ("奶奶", "nai nai"), ("外公", "wai gong"),
    ("外婆", "wai po"), ("叔叔", "shu shu"), ("阿姨", "a yi"), ("闺蜜", "gui mi"),
    ("老铁", "lao tie"), ("对象", "dui xiang"), ("男朋友", "nan peng you"), ("女朋友", "nv peng you"),
    ("老婆", "lao po"), ("老公", "lao gong"), ("媳妇", "xi fu"), ("宝宝", "bao bao"),
    ("宝贝", "bao bei"), ("姐姐", "jie jie"), ("哥哥", "ge ge"), ("妹妹", "mei mei"),
    ("弟弟", "di di"), ("朋友", "peng you"), ("兄弟", "xiong di"), ("姐妹", "jie mei"),
    ("孩子", "hai zi"), ("小孩", "xiao hai"), ("家里", "jia li"), ("回家", "hui jia"),
    ("回老家", "hui lao jia"), ("聚餐", "ju can"), ("小可爱", "xiao ke ai"), ("亲爱的", "qin ai de"),
    ("吃饭", "chi fan"), ("早饭", "zao fan"), ("午饭", "wu fan"), ("晚饭", "wan fan"),
    ("早餐", "zao can"), ("午餐", "wu can"), ("晚餐", "wan can"), ("夜宵", "ye xiao"),
    ("做饭", "zuo fan"), ("炒菜", "chao cai"), ("煮面", "zhu mian"), ("点外卖", "dian wai mai"),
    ("外卖", "wai mai"), ("饿了", "e le"), ("好饿", "hao e"), ("吃饱了", "chi bao le"),
    ("好吃", "hao chi"), ("火车", "huo che"), ("回车", "hui che"), ("喝茶", "he cha"),
    ("微辣", "wei la"), ("不辣", "bu la"), ("少冰", "shao bing"),
    ("去冰", "qu bing"), ("奶茶", "nai cha"), ("咖啡", "ka fei"), ("水果", "shui guo"),
    ("火锅", "huo guo"), ("烧烤", "shao kao"), ("麻辣烫", "ma la tang"), ("炸鸡", "zha ji"),
    ("超市", "chao shi"), ("菜市场", "cai shi chang"), ("买菜", "mai cai"), ("结账", "jie zhang"),
    ("买单", "mai dan"), ("打包", "da bao"), ("吃什么", "chi shen me"), ("吃饭了吗", "chi fan le ma"),
    ("出门", "chu men"), ("走路", "zou lu"), ("骑车", "qi che"), ("电动车", "dian dong che"),
    ("开车", "kai che"), ("打车", "da che"), ("网约车", "wang yue che"), ("公交车", "gong jiao che"),
    ("地铁", "di tie"), ("地铁站", "di tie zhan"), ("高铁", "gao tie"), ("火车站", "huo che zhan"),
    ("飞机", "fei ji"), ("机场", "ji chang"), ("堵车", "du che"), ("加油", "jia you"),
    ("停车", "ting che"), ("停车场", "ting che chang"), ("导航", "dao hang"), ("发定位", "fa ding wei"),
    ("迟到了", "chi dao le"), ("快到了", "kuai dao le"), ("在路上", "zai lu shang"), ("刚出发", "gang chu fa"),
    ("到家了", "dao jia le"), ("注意安全", "zhu yi an quan"), ("快递", "kuai di"), ("取快递", "qu kuai di"),
    ("驿站", "yi zhan"), ("菜鸟驿站", "cai niao yi zhan"), ("快递柜", "kuai di gui"), ("取件码", "qu jian ma"),
    ("发货", "fa huo"), ("收货", "shou huo"), ("退货", "tui huo"), ("换货", "huan huo"),
    ("退款", "tui kuan"), ("优惠券", "you hui quan"), ("太贵了", "tai gui le"), ("便宜点", "pian yi dian"),
    ("划算", "hua suan"), ("性价比", "xing jia bi"), ("转账", "zhuan zhang"), ("发红包", "fa hong bao"),
    ("收款", "shou kuan"), ("付款", "fu kuan"), ("扫码", "sao ma"), ("开发票", "kai fa piao"),
    ("充话费", "chong hua fei"), ("水电费", "shui dian fei"), ("交水电费", "jiao shui dian fei"),
    ("房租", "fang zu"), ("物业费", "wu ye fei"), ("多少钱", "duo shao qian"),
    ("上班", "shang ban"), ("下班", "xia ban"), ("请假", "qing jia"), ("调休", "tiao xiu"),
    ("年假", "nian jia"), ("加班", "jia ban"), ("开会", "kai hui"), ("出差", "chu chai"),
    ("发工资", "fa gong zi"), ("工资", "gong zi"), ("离职", "li zhi"), ("辞职", "ci zhi"),
    ("找工作", "zhao gong zuo"), ("面试", "mian shi"), ("老板", "lao ban"), ("同事", "tong shi"),
    ("领导", "ling dao"), ("客户", "ke hu"), ("写作业", "xie zuo ye"), ("作业", "zuo ye"),
    ("复习", "fu xi"), ("考试", "kao shi"), ("放学", "fang xue"), ("放假", "fang jia"),
    ("周末", "zhou mo"), ("老师", "lao shi"), ("同学", "tong xue"), ("学校", "xue xiao"),
    ("起床", "qi chuang"), ("睡觉", "shui jiao"), ("洗澡", "xi zao"), ("洗头", "xi tou"),
    ("洗衣服", "xi yi fu"), ("倒垃圾", "dao la ji"), ("开空调", "kai kong tiao"), ("空调", "kong tiao"),
    ("钥匙", "yao shi"), ("手机", "shou ji"), ("电脑", "dian nao"), ("微信", "wei xin"),
    ("充电", "chong dian"), ("充电器", "chong dian qi"), ("充电宝", "chong dian bao"), ("没电了", "mei dian le"),
    ("信号不好", "xin hao bu hao"), ("断网了", "duan wang le"), ("截图", "jie tu"),
    ("感冒", "gan mao"), ("发烧", "fa shao"), ("咳嗽", "ke sou"), ("头疼", "tou teng"),
    ("肚子疼", "du zi teng"), ("拉肚子", "la du zi"), ("嗓子疼", "sang zi teng"), ("失眠", "shi mian"),
    ("熬夜", "ao ye"), ("吃药", "chi yao"), ("医院", "yi yuan"), ("多喝热水", "duo he re shui"),
    ("天气", "tian qi"), ("天气预报", "tian qi yu bao"), ("降温", "jiang wen"), ("下雨了", "xia yu le"),
    ("下雪了", "xia xue le"), ("带伞", "dai san"), ("好冷", "hao leng"), ("好热", "hao re"),
    ("好困", "hao kun"), ("好累", "hao lei"), ("开心", "kai xin"), ("不开心", "bu kai xin"),
    ("难过", "nan guo"), ("生气", "sheng qi"), ("无聊", "wu liao"), ("在干嘛", "zai gan ma"),
    ("在吗", "zai ma"), ("在不在", "zai bu zai"), ("有空吗", "you kong ma"), ("什么时候", "shen me shi hou"),
    ("真的吗", "zhen de ma"), ("真的假的", "zhen de jia de"), ("好不好", "hao bu hao"), ("可以吗", "ke yi ma"),
    ("没事吧", "mei shi ba"), ("没问题", "mei wen ti"), ("没关系", "mei guan xi"), ("对不起", "dui bu qi"),
    ("不好意思", "bu hao yi si"), ("麻烦你了", "ma fan ni le"), ("辛苦了", "xin ku le"), ("谢谢", "xie xie"),
    ("等一下", "deng yi xia"), ("等会儿", "deng hui er"), ("一会儿见", "yi hui er jian"), ("明天见", "ming tian jian"),
    ("早点睡", "zao dian shui"), ("别熬夜", "bie ao ye"), ("晚安", "wan an"), ("早安", "zao an"),
    ("拜拜", "bai bai"), ("想你了", "xiang ni le"), ("好想你", "hao xiang ni"), ("知道了", "zhi dao le"),
    ("明白了", "ming bai le"), ("收到", "shou dao"), ("好的", "hao de"), ("嗯嗯", "en en"),
    ("哈哈", "ha ha"), ("哈哈哈", "ha ha ha"), ("太好了", "tai hao le"), ("太棒了", "tai bang le"),
    ("好厉害", "hao li hai"), ("确实", "que shi"), ("没错", "mei cuo"), ("听你的", "ting ni de"),
    ("什么", "shen me"), ("你好", "ni hao"), ("可以", "ke yi"), ("没有", "mei you"),
    ("没事", "mei shi"), ("明天", "ming tian"), ("今天", "jin tian"), ("现在", "xian zai"),
    ("刚才", "gang cai"), ("马上", "ma shang"), ("一起", "yi qi"), ("已经", "yi jing"),
    ("一直", "yi zhi"), ("一下", "yi xia"), ("一点", "yi dian"), ("一定", "yi ding"),
    ("喜欢", "xi huan"), ("觉得", "jue de"), ("希望", "xi wang"), ("需要", "xu yao"),
    ("应该", "ying gai"), ("其实", "qi shi"), ("但是", "dan shi"), ("不过", "bu guo"),
    ("因为", "yin wei"), ("所以", "suo yi"), ("如果", "ru guo"), ("虽然", "sui ran"),
    ("最近", "zui jin"), ("以后", "yi hou"), ("以前", "yi qian"), ("平时", "ping shi"),
]

# 自然真实聊天联想库（含完整自然问句、上下文续写与口语衔接，告别机械单字拼接）
CONVERSATIONAL_BOOST = {
    "怎么了": [
        "怎么了？", "怎么回事？", "怎么突然这样？", "发生什么事情了？", "你怎么了？",
        "呀", "啊", "呢", "没事吧？", "不开心吗？", "哪里不舒服？", "跟我说说",
        "别难过", "谁惹你了？", "还好吗？", "别着急", "慢慢说", "我在呢",
        "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "朋友", "兄弟"
    ],
    "怎么啦": [
        "怎么啦？", "怎么回事？", "发生什么事情了？", "怎么突然这样？", "没事吧？",
        "呀", "啊", "呢", "不开心吗？", "跟我说说", "别难过", "我在呢", "谁惹你了？",
        "哪里不舒服？", "还好吗？", "别着急", "慢慢说", "宝宝", "老婆", "老公"
    ],
    "不知道": [
        "不知道啊", "不知道怎么说", "不知道怎么办", "不知道呢", "不知道为什么",
        "啊", "呢", "呀", "怎么回事", "什么时候", "去哪", "吃什么", "该怎么办",
        "行不行", "对不对", "真的假的", "怎么弄", "能不能", "会不会", "有没有"
    ],
    "为什么": [
        "为什么？", "为什么呢", "为什么这样", "为什么呀", "为什么会这样？",
        "呀", "啊", "呢", "不说话", "不理我", "不行", "不可以", "要这样",
        "这么说", "这么做", "没告诉我", "这么晚", "不早说", "突然", "总是"
    ],
    "在干嘛": [
        "在干嘛呢？", "忙不忙？", "吃饭了吗？", "睡了吗？", "有空吗？",
        "呢", "呀", "啊", "在忙什么", "无聊吗", "出来玩吗", "想你了", "在家吗",
        "上班吗", "看剧吗", "打游戏吗", "休息了吗", "宝宝", "老婆", "老公", "朋友"
    ],
    "在吗": [
        "在吗？", "方便吗？", "有空吗？", "忙不忙？", "问你个事", "找你有点事",
        "呀", "啊", "在干嘛", "回我一下", "看到回我", "聊会儿", "出来玩",
        "吃了吗", "睡了吗", "宝宝", "老婆", "老公", "朋友", "老板", "老师"
    ],
    "你好": [
        "你好呀", "请问", "很高兴认识你", "在吗？", "方便吗？", "打扰一下",
        "请问一下", "我想问一下", "麻烦问一下", "最近怎么样？", "好久不见",
        "老板", "老师", "朋友", "美女", "帅哥", "姐姐", "哥哥", "师傅", "辛苦了"
    ],
    "早安": [
        "早安呀", "起床了吗？", "睡得好吗？", "记得吃早饭", "新的一天加油",
        "今天也要开心", "天气真好", "上班了吗？", "醒了吗？", "吃早餐了吗？",
        "宝宝", "宝贝", "老婆", "老公", "媳妇", "朋友", "顺顺利利"
    ],
    "晚安": [
        "晚安呀", "好梦", "早点睡", "别熬夜", "盖好被子", "做个好梦",
        "睡个好觉", "辛苦一天了", "好好休息", "明天见", "明天聊", "早点休息",
        "别玩手机了", "快睡吧", "爱你", "么么哒", "抱抱", "宝宝", "老婆", "老公"
    ],
    "吃饭了吗": [
        "吃的什么？", "饿不饿？", "记得按时吃饭", "别饿着", "我刚吃完",
        "还没吃呢", "一起吃吗？", "点外卖了吗？", "自己做的吗？", "好吃吗？",
        "吃饱了吗？", "多吃点", "宝宝", "老婆", "老公", "妈", "爸"
    ],
    "吃什么": [
        "吃什么好呢？", "随便", "都行", "你决定", "听你的", "火锅", "烧烤",
        "面条", "饺子", "炒菜", "点外卖", "奶茶", "炸鸡", "麻辣烫",
        "出去吃", "自己做", "今天", "中午", "晚上"
    ],
    "外卖": [
        "到了吗？", "还没到", "放门口就行", "放前台", "谢谢", "辛苦了",
        "点好了", "不要辣", "微辣", "少放盐", "超时了", "快到了", "小哥"
    ],
    "快递": [
        "到了吗？", "取件码", "在驿站", "菜鸟驿站", "快递柜", "帮我拿一下",
        "发货了吗？", "什么时候到", "放门口", "退货", "寄快递", "单号", "派送中"
    ],
    "上班": [
        "了吗？", "路上", "堵车", "迟到了", "打卡", "摸鱼", "好累", "好困",
        "忙吗？", "加班", "几点下班？", "请假", "开会", "出差", "发工资", "辛苦了"
    ],
    "下班": [
        "了吗？", "回家", "去哪", "吃什么？", "一起吃饭吗？", "顺路", "堵车",
        "坐地铁", "打车", "刚出公司", "在路上", "快到了", "加班", "好累", "取快递"
    ],
    "回家": [
        "了吗？", "路上注意安全", "几点到？", "快到了", "在路上", "吃饭", "做饭",
        "休息", "洗澡", "睡觉", "洗衣服", "拿快递", "买菜", "带点水果", "开门"
    ],
    "天气": [
        "真好", "怎么样？", "好热", "好冷", "下雨了", "下雪了", "降温了",
        "记得带伞", "多穿点", "注意保暖", "别感冒了", "预报", "晴天", "阴天"
    ],
    "感冒": [
        "了吗？", "好点了吗？", "吃药了吗？", "多喝热水", "好好休息", "早点睡",
        "注意保暖", "发烧", "咳嗽", "嗓子疼", "头疼", "看医生", "去医院", "别熬夜"
    ],
    "谢谢": [
        "谢谢你", "辛苦了", "麻烦你了", "太感谢了", "不好意思", "非常感谢",
        "呀", "啦", "老板", "老师", "姐姐", "哥哥", "师傅", "朋友", "帮忙"
    ],
    "对不起": [
        "我错了", "原谅我好不好", "别生气了", "不是故意的", "让你难过了",
        "下次注意", "真的抱歉", "非常抱歉", "不好意思", "打扰了", "麻烦你了",
        "是我不对", "别生我气", "宝宝", "老婆", "老公"
    ],
    "不好意思": [
        "打扰了", "麻烦你了", "久等了", "来晚了", "刚看到", "没注意", "我忘了",
        "实在抱歉", "请问", "借过一下", "耽误你时间了", "刚才在忙", "回晚了", "发错了"
    ],
    "没关系": [
        "别在意", "没事的", "不用客气", "不用道歉", "下次注意就好", "理解",
        "不着急", "慢慢来", "小事一桩", "别放在心上", "我没生气", "真的没事", "好的"
    ],
    "想你了": [
        "好想见你", "什么时候见面？", "你在干嘛呢？", "抱抱", "么么哒",
        "超级想你", "特别想你", "你也想我了吗？", "快回来吧", "好想抱抱你", "爱你",
        "宝宝", "宝贝", "老婆", "老公"
    ],
    "好的": [
        "没问题", "谢谢", "知道了", "收到", "明白", "辛苦了", "一会儿见",
        "明天见", "马上去", "我看看", "这就去", "交给我吧", "放心吧", "听你的",
        "那先这样", "有事再联系", "拜拜", "晚安"
    ],
    "知道": [
        "知道了", "知道吗？", "怎么回事", "哪里", "什么时候", "为什么",
        "这件事", "结果", "原因", "情况", "答案", "是谁", "在哪", "就好", "就行"
    ],
    "真的": [
        "真的吗？", "真的假的？", "很", "太", "好", "棒", "厉害", "喜欢",
        "开心", "不错", "辛苦了", "谢谢", "抱歉", "好累", "绝了", "无语", "没想到"
    ],
    "今天": [
        "天气怎么样", "天气真好", "好热", "好冷", "下雨了", "开心", "好累",
        "上班", "休息", "放假", "周末", "加班", "回家", "吃饭", "有空吗？",
        "忙吗？", "干嘛", "吃什么？"
    ],
    "明天": [
        "见", "天气", "早上", "中午", "下午", "晚上", "上班", "休息", "放假",
        "有空吗？", "忙吗？", "吃什么？", "几点出发？", "开会", "出差", "一起", "再聊"
    ],
    "最近": [
        "怎么样？", "忙吗？", "还好吗？", "好累", "挺好的", "有点忙", "一直在",
        "有空吗？", "出来聚聚", "天气", "熬夜", "失眠", "工作", "生活", "身体"
    ],
    "我": [
        "们", "的", "想", "要", "在", "去", "也", "就", "不", "没", "知道", "觉得",
        "喜欢", "爱", "可以", "已经", "真的", "现在", "今天", "明天", "马上",
        "一会儿", "先", "没事", "来了", "到了", "好了", "知道了", "回来", "回去"
    ],
    "你": [
        "怎么了？", "在干嘛？", "吃饭了吗？", "睡了吗？", "没事吧？", "有空吗？",
        "在哪？", "什么时候", "为什么", "知道吗？", "觉得呢？", "还好吗？",
        "们", "的", "好", "辛苦了", "注意安全", "早点休息", "别着急", "慢慢来"
    ],
}

# 高频三元上下文（prev2, prev1 -> next）自然语境增强
CHAT_TRIGRAMS = [
    ("今天", "天气", ["真好", "怎么样？", "不错", "好热", "好冷", "预报", "有点凉"]),
    ("明天", "天气", ["怎么样？", "预报", "会下雨吗？", "不错", "好冷", "好热"]),
    ("你", "现在", ["在哪？", "在干嘛？", "有空吗？", "忙吗？", "到家了吗？", "方便吗？"]),
    ("我", "现在", ["在路上", "在家", "在公司", "有点忙", "马上过去", "刚下班", "准备出门"]),
    ("你", "觉得", ["怎么样？", "行不行？", "好不好？", "合适吗？", "可以吗？", "呢？"]),
    ("我", "觉得", ["可以", "不错", "挺好的", "没问题", "有点贵", "不太合适", "还行"]),
    ("你", "今天", ["忙吗？", "有空吗？", "上班吗？", "开心吗？", "累不累？", "吃什么？"]),
    ("我", "今天", ["休息", "上班", "加班", "有点累", "挺开心的", "不出门", "有空"]),
    ("你", "明天", ["有空吗？", "上班吗？", "几点起？", "去哪？", "忙吗？"]),
    ("我", "明天", ["有空", "上班", "休息", "出差", "早起", "去找你", "告诉你"]),
    ("我", "已经", ["到了", "到家了", "吃过了", "发给你了", "知道了", "准备好了", "出门了"]),
    ("你", "已经", ["到了吗？", "睡了吗？", "吃过了吗？", "回家了吗？", "下班了吗？"]),
    ("我", "马上", ["就到", "回来", "出门", "发给你", "看看", "过去", "下班"]),
    ("发生", "什么", ["事情了？", "事了？", "情况？"]),
    ("怎么", "突然", ["这样？", "这么说？", "问这个？", "下雨了？", "不开心了？"]),
    ("什么", "时候", ["回来？", "有空？", "见面？", "出发？", "下班？", "放假？", "到？"]),
    ("不", "知道", ["怎么说", "怎么办", "为什么", "啊", "呢", "去哪", "吃什么"]),
    ("没", "什么", ["事", "问题", "意思", "区别", "感觉", "变化"]),
]


def ensure_rime_ice():
    if os.path.isdir(os.path.join(TMP_REPO, "cn_dicts")):
        print(f"[build_dicts] Using existing rime-ice at {TMP_REPO}")
        return
    if os.path.exists(TMP_REPO):
        shutil.rmtree(TMP_REPO)
    print("[build_dicts] Cloning iDvel/rime-ice (shallow)...")
    subprocess.run(
        ["git", "clone", "--depth", "1", "https://github.com/iDvel/rime-ice.git", TMP_REPO],
        check=True,
    )


def iter_dict_yaml(path):
    in_body = False
    has_header_end = False
    with open(path, "r", encoding="utf-8", errors="ignore") as f:
        lines = f.readlines()
    for line in lines:
        if line.strip() == "...":
            has_header_end = True
            break
    for line in lines:
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        if has_header_end and not in_body:
            if s == "...":
                in_body = True
            continue
        yield s


def normalize_pinyin_tokens(py_str):
    tokens = []
    for raw in py_str.strip().lower().split():
        clean = re.sub(r"[^a-z]", "", raw)
        if clean:
            tokens.append(clean)
    return tokens


def is_daily_clean_word(word, standard_chars):
    if not word or not CJK_RE.match(word):
        return False
    if standard_chars and not all(ch in standard_chars for ch in word):
        return False
    if NON_DAILY_RE.search(word):
        return False
    return True


def parse_all_dicts():
    cn_dir = os.path.join(TMP_REPO, "cn_dicts")
    char_py_best = {}
    standard_chars = set()
    words_map = {}

    def add_word(word, tokens, freq, max_len=7):
        if not word or not tokens:
            return
        if not CJK_RE.match(word) or len(word) > max_len:
            return
        full_py = "".join(tokens)
        initials = "".join(t[0] for t in tokens)
        py_spaced = " ".join(tokens)
        if not full_py or not initials or not py_spaced:
            return
        key = (word, full_py)
        prev = words_map.get(key)
        if prev is None or freq > prev[2]:
            words_map[key] = (initials, py_spaced, freq)

    # 1. 加载 8105 标准常用汉字（100% 保留）
    single_8105 = os.path.join(cn_dir, "8105.dict.yaml")
    if os.path.exists(single_8105):
        print("[build_dicts] Parsing standard daily chars: 8105.dict.yaml")
        for line in iter_dict_yaml(single_8105):
            parts = line.split("\t")
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            if len(word) != 1 or not CJK_RE.match(word):
                continue
            tokens = normalize_pinyin_tokens(parts[1])
            if len(tokens) != 1:
                continue
            freq = 100
            if len(parts) >= 3 and parts[2].strip().isdigit():
                freq = int(parts[2].strip())
            freq = max(freq, 50)
            py = tokens[0]
            standard_chars.add(word)
            add_word(word, tokens, freq, max_len=1)
            cur = char_py_best.get(word)
            if cur is None or freq > cur[0]:
                char_py_best[word] = (freq, py)

    existing_word_py = {}
    phrase_freq_all = collections.defaultdict(int)
    filtered_out_count = 0

    # 2. 全面收录现代中文词汇：base + ext + tencent + others（涵盖日常、口语、网词、成语、地名、人名、常见领域词）
    daily_sources = [
        (os.path.join(cn_dir, "base.dict.yaml"), "base"),
        (os.path.join(cn_dir, "ext.dict.yaml"), "ext"),
        (os.path.join(cn_dir, "tencent.dict.yaml"), "tencent"),
        (os.path.join(cn_dir, "others.dict.yaml"), "others"),
    ]

    for path, source_kind in daily_sources:
        if not os.path.exists(path):
            continue
        bname = os.path.basename(path)
        print(f"[build_dicts] Parsing balanced dict: {bname}")
        for line in iter_dict_yaml(path):
            parts = line.split("\t")
            word = parts[0].strip()
            max_wlen = 7 if source_kind == "base" else 6
            if len(word) < 2 or len(word) > max_wlen:
                filtered_out_count += 1
                continue
            if not is_daily_clean_word(word, standard_chars):
                filtered_out_count += 1
                continue

            tokens = None
            freq = 120

            if len(parts) >= 3:
                cand_tokens = normalize_pinyin_tokens(parts[1])
                if len(cand_tokens) == len(word):
                    tokens = cand_tokens
                if parts[2].strip().isdigit():
                    freq = int(parts[2].strip())
            elif len(parts) == 2:
                col2 = parts[1].strip()
                if col2.isdigit():
                    freq = int(col2)
                else:
                    cand_tokens = normalize_pinyin_tokens(col2)
                    if len(cand_tokens) == len(word):
                        tokens = cand_tokens
                        freq = 280

            if source_kind == "tencent":
                min_f = 60 if len(word) <= 3 else (160 if len(word) == 4 else 500)
                if freq < min_f:
                    filtered_out_count += 1
                    continue
                if len(word) <= 3:
                    freq = max(freq, 220)
            elif source_kind == "ext":
                min_f = 40 if len(word) <= 4 else 150
                if freq < min_f:
                    filtered_out_count += 1
                    continue
            elif source_kind == "others":
                if len(word) >= 6 and freq < 100:
                    filtered_out_count += 1
                    continue
            else:
                if len(word) >= 6 and freq < 40:
                    filtered_out_count += 1
                    continue

            if freq > phrase_freq_all[word]:
                phrase_freq_all[word] = freq

            if tokens is None:
                if word in existing_word_py:
                    tokens = existing_word_py[word]
                else:
                    inferred = []
                    ok = True
                    for ch in word:
                        entry = char_py_best.get(ch)
                        if entry is None:
                            ok = False
                            break
                        inferred.append(entry[1])
                    if ok:
                        tokens = inferred
            else:
                if word not in existing_word_py:
                    existing_word_py[word] = tokens

            if tokens is not None:
                add_word(word, tokens, freq, max_len=7)

    # 3. 注入高频聊天短句、简拼热词、网词、成语与生活用词
    for rank_idx, (w, py_str) in enumerate(CHAT_HIGH_FREQ_BOOST):
        tokens = normalize_pinyin_tokens(py_str)
        if len(tokens) == len(w) and CJK_RE.match(w):
            boost_freq = 800000 - rank_idx * 400
            add_word(w, tokens, boost_freq, max_len=8)
            phrase_freq_all[w] = max(phrase_freq_all[w], boost_freq)
            for ch, tk in zip(w, tokens):
                if ch not in char_py_best:
                    char_py_best[ch] = (50, tk)

    for prev, nexts in CONVERSATIONAL_BOOST.items():
        for raw_w in [prev] + nexts:
            w = re.sub(r"[？?！!，,。.\s]+$", "", raw_w)
            if not CJK_RE.match(w) or len(w) > 8:
                continue
            phrase_freq_all[w] = max(phrase_freq_all[w], 20000)
            if w in existing_word_py:
                add_word(w, existing_word_py[w], 40000, max_len=8)
            else:
                inferred = [char_py_best[c][1] for c in w if c in char_py_best]
                if len(inferred) == len(w):
                    add_word(w, inferred, 40000, max_len=8)

    print(
        f"[build_dicts] Balanced entries={len(words_map)}, phrases={len(phrase_freq_all)}, "
        f"purged non-daily={filtered_out_count}"
    )
    return words_map, phrase_freq_all


def write_pinyin_db(words_map):
    os.makedirs(ASSETS_DIR, exist_ok=True)
    db_path = os.path.join(ASSETS_DIR, "pinyin.db")
    if os.path.exists(db_path):
        os.remove(db_path)

    singles = []
    multis = []
    for (word, full_py), (initials, py_spaced, freq) in words_map.items():
        if len(word) == 1:
            singles.append((word, full_py, initials, py_spaced, freq))
        else:
            multis.append((word, full_py, initials, py_spaced, freq))

    multis.sort(key=lambda x: x[4], reverse=True)
    budget = max(0, MAX_PINYIN_ENTRIES - len(singles))
    selected = singles + multis[:budget]

    conn = sqlite3.connect(db_path)
    cur = conn.cursor()
    cur.execute("PRAGMA synchronous = OFF")
    cur.execute("PRAGMA journal_mode = MEMORY")
    cur.execute("PRAGMA page_size = 4096")
    cur.execute("""
        CREATE TABLE words (
            word TEXT NOT NULL,
            full_py TEXT NOT NULL,
            initials TEXT NOT NULL,
            py_spaced TEXT NOT NULL,
            freq INTEGER NOT NULL
        )
    """)
    cur.executemany(
        "INSERT INTO words (word, full_py, initials, py_spaced, freq) VALUES (?, ?, ?, ?, ?)",
        selected,
    )
    cur.execute("CREATE INDEX idx_full_py ON words(full_py, freq DESC)")
    cur.execute("CREATE INDEX idx_initials ON words(initials, freq DESC)")
    cur.execute("CREATE INDEX idx_word ON words(word)")
    conn.commit()
    cur.execute("VACUUM")
    conn.close()

    size_mb = os.path.getsize(db_path) / (1024 * 1024)
    print(f"[build_dicts] Built pinyin.db: {len(selected)} entries ({size_mb:.2f} MB)")


def write_predict_db(phrase_freq_all):
    os.makedirs(ASSETS_DIR, exist_ok=True)
    db_path = os.path.join(ASSETS_DIR, "predict.db")
    if os.path.exists(db_path):
        os.remove(db_path)

    bigrams = collections.defaultdict(lambda: collections.defaultdict(int))
    trigrams = collections.defaultdict(lambda: collections.defaultdict(int))

    for phrase, freq in phrase_freq_all.items():
        L = len(phrase)
        if L < 2 or L > 8:
            continue
        base_w = max(1, min(freq, 500000))
        max_split = min(4, L - 1)
        for k in range(1, max_split + 1):
            prev = phrase[:k]
            nxt = phrase[k:]
            if not prev or not nxt:
                continue
            bonus = 2 if len(nxt) <= 3 else 1
            bigrams[prev][nxt] += base_w * bonus

        # 从 3~7 字短语自动提取 2 词三元语境 (prev2, prev1) -> next
        if L == 3:
            trigrams[(phrase[0], phrase[1])][phrase[2]] += base_w
        elif L == 4:
            trigrams[(phrase[0], phrase[1])][phrase[2:]] += base_w * 2
            trigrams[(phrase[:2], phrase[2])][phrase[3]] += base_w
        elif L >= 5:
            trigrams[(phrase[:2], phrase[2:4])][phrase[4:]] += base_w * 2
            trigrams[(phrase[0], phrase[1:3])][phrase[3:]] += base_w
            for i in range(1, L - 2):
                prev2 = phrase[i:i + 2]
                nxt2 = phrase[i + 2:]
                if 1 <= len(nxt2) <= 3:
                    bigrams[prev2][nxt2] += max(1, base_w // 2)

    # 注入自然聊天联想（高优先级）
    for prev, next_list in CONVERSATIONAL_BOOST.items():
        total = len(next_list)
        for idx, nxt in enumerate(next_list):
            score = 3000000 + (total - idx) * 15000
            if score > bigrams[prev][nxt]:
                bigrams[prev][nxt] = score

    # 注入高频聊天三元语境
    for p2, p1, next_list in CHAT_TRIGRAMS:
        total = len(next_list)
        for idx, nxt in enumerate(next_list):
            score = 4000000 + (total - idx) * 20000
            if score > trigrams[(p2, p1)][nxt]:
                trigrams[(p2, p1)][nxt] = score

    all_bigram_rows = []
    prev_scores = []
    for prev, nxt_dict in bigrams.items():
        top_score = max(nxt_dict.values())
        priority = (
            top_score
            + (1000000 if len(prev) == 1 else 0)
            + (6000000 if prev in CONVERSATIONAL_BOOST else 0)
        )
        prev_scores.append((priority, prev))
    prev_scores.sort(key=lambda x: x[0], reverse=True)

    for _, prev in prev_scores:
        nxt_dict = bigrams[prev]
        top_items = sorted(nxt_dict.items(), key=lambda x: x[1], reverse=True)[:MAX_PREDICT_PER_PREV]
        for nxt, w in top_items:
            all_bigram_rows.append((prev, nxt, int(w)))
        if len(all_bigram_rows) >= MAX_PREDICT_TOTAL:
            break

    all_trigram_rows = []
    tri_scores = []
    for key, nxt_dict in trigrams.items():
        tri_scores.append((max(nxt_dict.values()), key))
    tri_scores.sort(key=lambda x: x[0], reverse=True)

    for _, (p2, p1) in tri_scores:
        nxt_dict = trigrams[(p2, p1)]
        top_items = sorted(nxt_dict.items(), key=lambda x: x[1], reverse=True)[:MAX_TRIGRAM_PER_KEY]
        for nxt, w in top_items:
            all_trigram_rows.append((p2, p1, nxt, int(w)))
        if len(all_trigram_rows) >= MAX_TRIGRAM_TOTAL:
            break

    conn = sqlite3.connect(db_path)
    cur = conn.cursor()
    cur.execute("PRAGMA synchronous = OFF")
    cur.execute("PRAGMA journal_mode = MEMORY")
    cur.execute("PRAGMA page_size = 4096")
    cur.execute("""
        CREATE TABLE bigrams (
            prev TEXT NOT NULL,
            next TEXT NOT NULL,
            weight INTEGER NOT NULL
        )
    """)
    cur.execute("""
        CREATE TABLE trigrams (
            prev2 TEXT NOT NULL,
            prev1 TEXT NOT NULL,
            next TEXT NOT NULL,
            weight INTEGER NOT NULL
        )
    """)
    cur.executemany(
        "INSERT INTO bigrams (prev, next, weight) VALUES (?, ?, ?)",
        all_bigram_rows,
    )
    cur.executemany(
        "INSERT INTO trigrams (prev2, prev1, next, weight) VALUES (?, ?, ?, ?)",
        all_trigram_rows,
    )
    cur.execute("CREATE INDEX idx_prev ON bigrams(prev, weight DESC)")
    cur.execute("CREATE INDEX idx_trigram ON trigrams(prev2, prev1, weight DESC)")
    conn.commit()
    cur.execute("VACUUM")
    conn.close()

    size_mb = os.path.getsize(db_path) / (1024 * 1024)
    print(
        f"[build_dicts] Built predict.db: bigrams={len(all_bigram_rows)}, "
        f"trigrams={len(all_trigram_rows)} ({size_mb:.2f} MB)"
    )


def main():
    ensure_rime_ice()
    words_map, phrase_freq_all = parse_all_dicts()
    write_pinyin_db(words_map)
    write_predict_db(phrase_freq_all)
    print("[build_dicts] Done!")


if __name__ == "__main__":
    main()
