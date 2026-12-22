#!/usr/bin/env python3
"""
听写输入法 v1.0.13 日常生活打字词库与联想库构建脚本（仅在 GitHub Actions 打包阶段运行）：
1. 仅保留《通用规范汉字表》8105 标准常用汉字（彻底清理 41448 生僻/古籍/异体字）
2. 仅从现代核心词库 (base.dict.yaml) 与高频口语词库 (tencent.dict.yaml) 中筛选现代日常生活高频词，
   自动清理百科生僻词、机构公司后缀、专业化学/药剂名、古代官职等与日常打字无关的词汇
3. 大幅扩充现代日常生活打字用词与聊天上下文联想（家庭、吃喝外卖、出行交通、购物快递、工作学习、居家琐事、健康天气、高频口语）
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

# 精简聚焦现代日常高频词，杜绝冷门噪声挤占候选栏
MAX_PINYIN_ENTRIES = 260000
MAX_PREDICT_PER_PREV = 48
MAX_PREDICT_TOTAL = 620000

# 清理与“日常生活打字用词”无关的机构/化学/药剂/古官职/行政生僻后缀正则
NON_DAILY_RE = re.compile(
    r"(有限公司|股份公司|股份有限公司|集团有限公司|有限责任公司|人民政府|委员会|管理局|"
    r"自治区|自治州|自治县|办事处|居委会|村委会|检察院|电视台|广播电台|出版社|"
    r"研究所|研究院|设计院|科技园|工业园|开发区|保税区|示范区|试验区|"
    r"盐酸|硫酸|碳酸|硝酸|磷酸|氯化|氧化|氢氧|乙烯|丙烯|丁烷|丙烷|苯酚|甲醛|乙醛|"
    r"注射液|口服液|颗粒剂|片剂|胶囊剂|滴眼液|软膏剂|气雾剂|综合征|并发症|冠状动脉|"
    r"太监|丞相|宰相|朝廷|御史|节度使|知府|知县|巡抚|总督|翰林|尚书省|中书省|军机处|"
    r"之乎者也|焉哉|兮$|矣$|乎$|哉$|焉$|欤$)"
)

# 大幅扩充现代日常生活打字高频用词（全场景口语与生活高频词显式置顶）
CHAT_HIGH_FREQ_BOOST = [
    # --- ZH / ZD 高频聊天双字词 ---
    ("之后", "zhi hou"), ("最后", "zui hou"), ("正好", "zheng hao"), ("最好", "zui hao"),
    ("真好", "zhen hao"), ("账号", "zhang hao"), ("招呼", "zhao hu"), ("找回", "zhao hui"),
    ("只好", "zhi hao"), ("做好", "zuo hao"), ("总会", "zong hui"), ("真话", "zhen hua"),
    ("祝贺", "zhu he"), ("自豪", "zi hao"), ("中华", "zhong hua"), ("综合", "zong he"),
    ("组合", "zu he"), ("智慧", "zhi hui"), ("指挥", "zhi hui"), ("转化", "zhuan hua"),
    ("整合", "zheng he"), ("震撼", "zhen han"), ("追回", "zhui hui"), ("召回", "zhao hui"),
    ("总和", "zong he"), ("直呼", "zhi hu"), ("转行", "zhuan hang"), ("装潢", "zhuang huang"),
    ("走红", "zou hong"), ("中号", "zhong hao"), ("整活", "zheng huo"), ("早回", "zao hui"),
    ("在乎", "zai hu"), ("再会", "zai hui"), ("脏话", "zang hua"),

    ("知道", "zhi dao"), ("真的", "zhen de"), ("找到", "zhao dao"), ("早点", "zao dian"),
    ("值得", "zhi de"), ("重点", "zhong dian"), ("自动", "zi dong"), ("最大", "zui da"),
    ("最低", "zui di"), ("账单", "zhang dan"), ("指定", "zhi ding"), ("针对", "zhen dui"),
    ("指导", "zhi dao"), ("制度", "zhi du"), ("字典", "zi dian"), ("坐等", "zuo deng"),
    ("终点", "zhong dian"), ("中等", "zhong deng"), ("自带", "zi dai"), ("直达", "zhi da"),
    ("走动", "zou dong"), ("转动", "zhuan dong"), ("主打", "zhu da"), ("站点", "zhan dian"),
    ("诊断", "zhen duan"), ("整点", "zheng dian"), ("注定", "zhu ding"), ("中断", "zhong duan"),
    ("周到", "zhou dao"), ("做东", "zuo dong"), ("阻挡", "zu dang"), ("真多", "zhen duo"),

    # --- 1. 家庭与亲友聊天 ---
    ("爸妈", "ba ma"), ("老爸", "lao ba"), ("老妈", "lao ma"), ("爸爸", "ba ba"),
    ("妈妈", "ma ma"), ("爷爷", "ye ye"), ("奶奶", "nai nai"), ("外公", "wai gong"),
    ("外婆", "wai po"), ("叔叔", "shu shu"), ("阿姨", "a yi"), ("舅舅", "jiu jiu"),
    ("姑姑", "gu gu"), ("表哥", "biao ge"), ("表姐", "biao jie"), ("表弟", "biao di"),
    ("表妹", "biao mei"), ("闺蜜", "gui mi"), ("老铁", "lao tie"), ("铁子", "tie zi"),
    ("对象", "dui xiang"), ("男朋友", "nan peng you"), ("女朋友", "nv peng you"),
    ("老婆", "lao po"), ("老公", "lao gong"), ("媳妇", "xi fu"), ("宝宝", "bao bao"),
    ("宝贝", "bao bei"), ("姐姐", "jie jie"), ("哥哥", "ge ge"), ("妹妹", "mei mei"),
    ("弟弟", "di di"), ("朋友", "peng you"), ("兄弟", "xiong di"), ("姐妹", "jie mei"),
    ("孩子", "hai zi"), ("小孩", "xiao hai"), ("家里", "jia li"), ("回家", "hui jia"),
    ("回老家", "hui lao jia"), ("串门", "chuan men"), ("聚餐", "ju can"), ("唠嗑", "lao ke"),
    ("聊会天", "liao hui tian"), ("小可爱", "xiao ke ai"), ("亲爱的", "qin ai de"), ("么么哒", "me me da"),

    # --- 2. 吃喝、外卖与买菜做饭 ---
    ("吃饭", "chi fan"), ("早饭", "zao fan"), ("午饭", "wu fan"), ("晚饭", "wan fan"),
    ("早餐", "zao can"), ("午餐", "wu can"), ("晚餐", "wan can"), ("夜宵", "ye xiao"),
    ("做饭", "zuo fan"), ("炒菜", "chao cai"), ("煮面", "zhu mian"), ("煲汤", "bao tang"),
    ("点外卖", "dian wai mai"), ("外卖", "wai mai"), ("饿了", "e le"), ("好饿", "hao e"),
    ("吃饱了", "chi bao le"), ("好吃", "hao chi"), ("真香", "zhen xiang"), ("太咸了", "tai xian le"),
    ("太辣了", "tai la le"), ("不辣", "bu la"), ("微辣", "wei la"), ("中辣", "zhong la"),
    ("特辣", "te la"), ("微糖", "wei tang"), ("少冰", "shao bing"), ("去冰", "qu bing"),
    ("奶茶", "nai cha"), ("咖啡", "ka fei"), ("矿泉水", "kuang quan shui"), ("白开水", "bai kai shui"),
    ("水果", "shui guo"), ("蔬菜", "shu cai"), ("猪肉", "zhu rou"), ("牛肉", "niu rou"),
    ("羊肉", "yang rou"), ("鸡肉", "ji rou"), ("鸡蛋", "ji dan"), ("青菜", "qing cai"),
    ("西红柿", "xi hong shi"), ("土豆", "tu dou"), ("黄瓜", "huang gua"), ("大米", "da mi"),
    ("面条", "mian tiao"), ("饺子", "jiao zi"), ("包子", "bao zi"), ("火锅", "huo guo"),
    ("烧烤", "shao kao"), ("麻辣烫", "ma la tang"), ("炸鸡", "zha ji"), ("汉堡", "han bao"),
    ("超市", "chao shi"), ("菜市场", "cai shi chang"), ("买菜", "mai cai"), ("结账", "jie zhang"),
    ("买单", "mai dan"), ("打包", "da bao"), ("堂食", "tang shi"), ("团购", "tuan gou"),
    ("吃什么", "chi shen me"), ("吃饭了吗", "chi fan le ma"), ("喝水", "he shui"),

    # --- 3. 出行与交通 ---
    ("出门", "chu men"), ("走路", "zou lu"), ("骑车", "qi che"), ("电动车", "dian dong che"),
    ("开车", "kai che"), ("打车", "da che"), ("网约车", "wang yue che"), ("顺风车", "shun feng che"),
    ("公交", "gong jiao"), ("公交车", "gong jiao che"), ("地铁", "di tie"), ("地铁站", "di tie zhan"),
    ("高铁", "gao tie"), ("火车", "huo che"), ("火车站", "huo che zhan"), ("飞机", "fei ji"),
    ("机场", "ji chang"), ("堵车", "du che"), ("塞车", "sai che"), ("红绿灯", "hong lv deng"),
    ("加油", "jia you"), ("加油站", "jia you zhan"), ("充电桩", "chong dian zhuang"),
    ("停车", "ting che"), ("停车场", "ting che chang"), ("停车费", "ting che fei"),
    ("导航", "dao hang"), ("发定位", "fa ding wei"), ("迷路", "mi lu"), ("迟到了", "chi dao le"),
    ("快到了", "kuai dao le"), ("在路上", "zai lu shang"), ("刚出发", "gang chu fa"),
    ("到家了", "dao jia le"), ("到了", "dao le"), ("安全到达", "an quan dao da"), ("注意安全", "zhu yi an quan"),

    # --- 4. 购物、快递与支付 ---
    ("快递", "kuai di"), ("取快递", "qu kuai di"), ("驿站", "yi zhan"), ("菜鸟驿站", "cai niao yi zhan"),
    ("快递柜", "kuai di gui"), ("取件码", "qu jian ma"), ("发货", "fa huo"), ("收货", "shou huo"),
    ("退货", "tui huo"), ("换货", "huan huo"), ("退款", "tui kuan"), ("差评", "cha ping"),
    ("好评", "hao ping"), ("包邮", "bao you"), ("打折", "da zhe"), ("优惠券", "you hui quan"),
    ("拼单", "pin dan"), ("砍价", "kan jia"), ("太贵了", "tai gui le"), ("便宜点", "pian yi dian"),
    ("划算", "hua suan"), ("性价比", "xing jia bi"), ("转账", "zhuan zhang"), ("发红包", "fa hong bao"),
    ("收款", "shou kuan"), ("付款", "fu kuan"), ("扫码", "sao ma"), ("余额", "yu e"),
    ("开发票", "kai fa piao"), ("充话费", "chong hua fei"), ("话费", "hua fei"),
    ("水电费", "shui dian fei"), ("交水电费", "jiao shui dian fei"), ("房租", "fang zu"),
    ("物业费", "wu ye fei"), ("多少钱", "duo shao qian"), ("买东西", "mai dong xi"),

    # --- 5. 工作与学习日常 ---
    ("上班", "shang ban"), ("下班", "xia ban"), ("打卡", "da ka"), ("迟到", "chi dao"),
    ("早退", "zao tui"), ("请假", "qing jia"), ("调休", "tiao xiu"), ("年假", "nian jia"),
    ("加班", "jia ban"), ("摸鱼", "mo yu"), ("开会", "kai hui"), ("出差", "chu chai"),
    ("发工资", "fa gong zi"), ("工资", "gong zi"), ("涨工资", "zhang gong zi"), ("奖金", "jiang jin"),
    ("离职", "li zhi"), ("辞职", "ci zhi"), ("找工作", "zhao gong zuo"), ("面试", "mian shi"),
    ("老板", "lao ban"), ("同事", "tong shi"), ("领导", "ling dao"), ("客户", "ke hu"),
    ("写作业", "xie zuo ye"), ("作业", "zuo ye"), ("复习", "fu xi"), ("考试", "kao shi"),
    ("放学", "fang xue"), ("放假", "fang jia"), ("周末", "zhou mo"), ("寒假", "han jia"),
    ("暑假", "shu jia"), ("老师", "lao shi"), ("同学", "tong xue"), ("学校", "xue xiao"),

    # --- 6. 居家、数码与生活琐事 ---
    ("起床", "qi chuang"), ("睡觉", "shui jiao"), ("午睡", "wu shui"), ("刷牙", "shua ya"),
    ("洗脸", "xi lian"), ("洗澡", "xi zao"), ("洗头", "xi tou"), ("洗衣服", "xi yi fu"),
    ("晒衣服", "shai yi fu"), ("叠衣服", "die yi fu"), ("扫地", "sao di"), ("拖地", "tuo di"),
    ("倒垃圾", "dao la ji"), ("垃圾", "la ji"), ("收拾", "shou shi"), ("整理", "zheng li"),
    ("开空调", "kai kong tiao"), ("空调", "kong tiao"), ("关灯", "guan deng"), ("开灯", "kai deng"),
    ("锁门", "suo men"), ("带钥匙", "dai yao shi"), ("钥匙", "yao shi"), ("门禁卡", "men jin ka"),
    ("打字", "da zi"), ("输入法", "shu ru fa"), ("语音", "yu yin"), ("识别", "shi bie"),
    ("语音识别", "yu yin shi bie"), ("文字", "wen zi"), ("词语", "ci yu"), ("表情", "biao qing"),
    ("删除", "shan chu"), ("删掉", "shan diao"), ("删了", "shan le"), ("复制", "fu zhi"),
    ("粘贴", "zhan tie"), ("剪切", "jian qie"), ("全选", "quan xuan"), ("取消", "qu xiao"), ("确定", "que ding"),
    ("剪贴板", "jian tie ban"), ("翻译", "fan yi"), ("光标", "guang biao"), ("搜索", "sou suo"),
    ("电子", "dian zi"), ("地址", "di zhi"), ("独自", "du zi"), ("肚子", "du zi"),
    ("点子", "dian zi"), ("段子", "duan zi"), ("袋子", "dai zi"), ("大字", "da zi"),
    ("手机", "shou ji"), ("电脑", "dian nao"), ("微信", "wei xin"), ("充电", "chong dian"),
    ("充电器", "chong dian qi"), ("充电宝", "chong dian bao"), ("没电了", "mei dian le"),
    ("充会电", "chong hui dian"), ("信号不好", "xin hao bu hao"), ("断网了", "duan wang le"),
    ("卡顿", "ka dun"), ("重启", "chong qi"), ("截屏", "jie ping"), ("截图", "jie tu"),
    ("剪头发", "jian tou fa"), ("理发", "li fa"), ("洗碗", "xi wan"), ("买药", "mai yao"),

    # --- 7. 健康、情绪与天气 ---
    ("感冒", "gan mao"), ("发烧", "fa shao"), ("咳嗽", "ke sou"), ("头疼", "tou teng"),
    ("头痛", "tou tong"), ("肚子疼", "du zi teng"), ("拉肚子", "la du zi"), ("嗓子疼", "sang zi teng"),
    ("上火", "shang huo"), ("过敏", "guo min"), ("失眠", "shi mian"), ("熬夜", "ao ye"),
    ("困死了", "kun si le"), ("累死了", "lei si le"), ("吃药", "chi yao"), ("看医生", "kan yi sheng"),
    ("医院", "yi yuan"), ("体检", "ti jian"), ("多喝热水", "duo he re shui"), ("注意保暖", "zhu yi bao nuan"),
    ("天气", "tian qi"), ("天气预报", "tian qi yu bao"), ("天冷了", "tian leng le"), ("天热了", "tian re le"),
    ("降温", "jiang wen"), ("升温", "sheng wen"), ("下雨", "xia yu"), ("下雨了", "xia yu le"),
    ("下雪了", "xia xue le"), ("带伞", "dai san"), ("雨伞", "yu san"), ("刮风", "gua feng"),
    ("出太阳", "chu tai yang"), ("晴天", "qing tian"), ("阴天", "yin tian"), ("好冷", "hao leng"),
    ("好热", "hao re"), ("好困", "hao kun"), ("好累", "hao lei"), ("开心", "kai xin"),
    ("不开心", "bu kai xin"), ("难过", "nan guo"), ("生气", "sheng qi"), ("无聊", "wu liao"),

    # --- 8. 高频聊天口语与短句 ---
    ("怎么了", "zen me le"), ("肿么了", "zhong me le"), ("怎么啦", "zen me la"),
    ("怎么样", "zen me yang"), ("怎么办", "zen me ban"), ("怎么回事", "zen me hui shi"),
    ("为什么", "wei shen me"), ("在干嘛", "zai gan ma"), ("干啥呢", "gan sha ne"),
    ("在吗", "zai ma"), ("在不在", "zai bu zai"), ("忙不忙", "mang bu mang"),
    ("有空吗", "you kong ma"), ("在哪呢", "zai na ne"), ("在哪里", "zai na li"),
    ("什么时候", "shen me shi hou"), ("啥意思", "sha yi si"), ("咋回事", "za hui shi"),
    ("真的吗", "zhen de ma"), ("真的假的", "zhen de jia de"), ("别闹了", "bie nao le"),
    ("行不行", "xing bu xing"), ("好不好", "hao bu hao"), ("可以吗", "ke yi ma"),
    ("没事吧", "mei shi ba"), ("没事儿", "mei shi er"), ("没问题", "mei wen ti"),
    ("没关系", "mei guan xi"), ("不用谢", "bu yong xie"), ("对不起", "dui bu qi"),
    ("不好意思", "bu hao yi si"), ("麻烦你了", "ma fan ni le"), ("辛苦了", "xin ku le"),
    ("谢谢", "xie xie"), ("谢谢你", "xie xie ni"), ("拜托了", "bai tuo le"),
    ("等一下", "deng yi xia"), ("等会儿", "deng hui er"), ("马上来", "ma shang lai"),
    ("一会儿见", "yi hui er jian"), ("明天见", "ming tian jian"), ("早点睡", "zao dian shui"),
    ("别熬夜", "bie ao ye"), ("晚安", "wan an"), ("早安", "zao an"), ("拜拜", "bai bai"),
    ("想你了", "xiang ni le"), ("好想你", "hao xiang ni"), ("知道了", "zhi dao le"),
    ("明白了", "ming bai le"), ("收到", "shou dao"), ("好的", "hao de"), ("嗯嗯", "en en"),
    ("哈哈", "ha ha"), ("哈哈哈", "ha ha ha"), ("笑死我了", "xiao si wo le"),
    ("太好了", "tai hao le"), ("太棒了", "tai bang le"), ("好厉害", "hao li hai"),
    ("太离谱了", "tai li pu le"), ("无语了", "wu yu le"), ("服了", "fu le"),
    ("绝了", "jue le"), ("确实", "que shi"), ("没错", "mei cuo"), ("行吧", "xing ba"),
    ("好吧", "hao ba"), ("算了吧", "suan le ba"), ("随便吧", "sui bian ba"),
    ("都行", "dou xing"), ("听你的", "ting ni de"), ("什么", "shen me"), ("你好", "ni hao"),
    ("可以", "ke yi"), ("没有", "mei you"), ("没事", "mei shi"), ("明天", "ming tian"),
    ("今天", "jin tian"), ("现在", "xian zai"), ("刚才", "gang cai"), ("马上", "ma shang"),
    ("一起", "yi qi"), ("已经", "yi jing"), ("一直", "yi zhi"), ("一下", "yi xia"),
    ("一点", "yi dian"), ("一定", "yi ding"), ("一般", "yi ban"), ("以为", "yi wei"),
    ("喜欢", "xi huan"), ("觉得", "jue de"), ("希望", "xi wang"), ("需要", "xu yao"),
    ("应该", "ying gai"), ("其实", "qi shi"), ("但是", "dan shi"), ("不过", "bu guo"),
    ("因为", "yin wei"), ("所以", "suo yi"), ("如果", "ru guo"), ("虽然", "sui ran"),
    ("最近", "zui jin"), ("以后", "yi hou"), ("以前", "yi qian"), ("平时", "ping shi"),
]

CONVERSATIONAL_BOOST = {
    "怎么了": [
        "呀", "啊", "呢", "嘛", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥",
        "妹妹", "弟弟", "小可爱", "亲爱的", "宝", "亲", "朋友", "兄弟", "姐妹", "傻瓜",
        "发生什么事了", "没事吧", "不开心吗", "怎么回事", "哪里不舒服", "跟我说说",
        "别难过", "出什么事了", "心情不好吗", "谁惹你了", "别着急", "慢慢说", "我在呢", "还好吗"
    ],
    "怎么啦": [
        "呀", "啊", "呢", "宝宝", "宝贝", "老婆", "老公", "姐姐", "小可爱", "亲爱的",
        "没事吧", "发生什么了", "不开心吗", "跟我说说", "别难过", "我在呢", "怎么回事",
        "谁惹你了", "哪里不舒服", "还好吗", "别着急", "慢慢说", "宝", "媳妇", "哥哥", "朋友"
    ],
    "在干嘛": [
        "呢", "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥",
        "小可爱", "亲爱的", "忙吗", "吃饭了吗", "睡了吗", "在忙什么", "无聊吗",
        "出来玩吗", "有空吗", "想你了", "在家吗", "上班吗", "看剧吗", "打游戏吗",
        "休息了吗", "朋友", "兄弟", "姐妹", "发呆吗", "还没睡吗"
    ],
    "在吗": [
        "呀", "啊", "亲", "宝宝", "宝贝", "老婆", "老公", "姐姐", "哥哥", "朋友",
        "兄弟", "姐妹", "老板", "老师", "方便吗", "有空吗", "忙吗", "问你个事",
        "找你有点事", "在干嘛", "回我一下", "看到回我", "急事", "聊会儿", "吃了吗", "睡了吗"
    ],
    "你好": [
        "呀", "啊", "请问", "很高兴认识你", "在吗", "方便吗", "打扰一下", "老板",
        "老师", "朋友", "美女", "帅哥", "姐姐", "哥哥", "师傅", "同学", "请问一下",
        "我想问一下", "麻烦问一下", "有空吗", "最近怎么样", "好久不见", "辛苦了", "谢谢"
    ],
    "早安": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "亲爱的", "朋友", "起床了吗", "睡得好吗", "记得吃早饭", "新的一天", "加油",
        "开心每一天", "今天也要加油", "天气真好", "上班了吗", "早呀", "醒了吗", "吃早餐了吗"
    ],
    "晚安": [
        "呀", "啊", "好梦", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥",
        "小可爱", "亲爱的", "早点睡", "别熬夜", "梦里见", "明天见", "盖好被子",
        "做个好梦", "睡个好觉", "辛苦一天了", "好好休息", "爱你", "么么哒", "抱抱", "明天聊"
    ],
    "吃饭了吗": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "吃的什么", "饿不饿", "去吃点东西", "记得按时吃饭", "别饿着", "我刚吃完",
        "还没吃呢", "一起吃吗", "点外卖了吗", "自己做的吗", "好吃吗", "吃饱了吗", "多吃点"
    ],
    "吃什么": [
        "呀", "啊", "呢", "好", "火锅", "烧烤", "面条", "饺子", "炒菜", "外卖",
        "奶茶", "炸鸡", "麻辣烫", "米饭", "包子", "随便", "都行", "你决定", "听你的",
        "我想吃", "出去吃", "自己做", "点外卖", "今天", "中午", "晚上", "早上"
    ],
    "外卖": [
        "到了", "到了吗", "还没到", "点好了", "吃什么", "小哥", "放门口", "放前台",
        "放在门口就行", "谢谢", "辛苦了", "备注", "不要辣", "微辣", "少放盐", "筷子",
        "勺子", "洒了", "超时了", "退单", "好评", "太慢了", "快到了"
    ],
    "快递": [
        "到了", "到了吗", "取件码", "在驿站", "菜鸟驿站", "快递柜", "帮我拿一下",
        "发了吗", "发货了", "什么时候到", "签收了", "放门口", "退货", "寄快递",
        "单号", "运费", "包邮", "破损了", "丢件了", "派送中", "今天到"
    ],
    "上班": [
        "了吗", "呢", "去", "了", "路上", "堵车", "迟到了", "打卡", "摸鱼", "好累",
        "好困", "忙吗", "加班", "几点下班", "休息", "请假", "调休", "开会", "出差",
        "发工资", "回家", "吃饭", "真不想去", "加油", "辛苦了"
    ],
    "下班": [
        "了吗", "了", "回家", "去哪", "吃什么", "一起吃饭", "顺路", "堵车", "坐地铁",
        "打车", "刚出公司", "在路上", "快到了", "加班", "终于", "好累", "休息",
        "买菜", "做饭", "取快递", "逛街", "看电影", "约一下"
    ],
    "回家": [
        "了吗", "了", "路上", "吃饭", "做饭", "休息", "洗澡", "睡觉", "洗衣服",
        "拿快递", "买菜", "带点水果", "钥匙", "开门", "几点到", "注意安全", "快到了",
        "在路上", "回老家", "过年", "周末", "一起"
    ],
    "天气": [
        "真好", "怎么样", "好热", "好冷", "太热了", "太冷了", "不错", "晴天", "阴天",
        "下雨了", "下雪了", "刮风", "降温了", "升温了", "预报", "记得带伞", "多穿点",
        "注意保暖", "别感冒了", "适合出门", "晒被子", "洗衣服"
    ],
    "感冒": [
        "了吗", "了", "发烧", "咳嗽", "流鼻涕", "嗓子疼", "头疼", "吃药了吗", "多喝热水",
        "看医生", "去医院", "好好休息", "早点睡", "注意保暖", "多穿点", "好点了吗",
        "严重吗", "买药", "喝点姜汤", "别熬夜"
    ],
    "谢谢": [
        "你", "啦", "呀", "啊", "老板", "老师", "姐姐", "哥哥", "师傅", "朋友",
        "兄弟", "姐妹", "大家", "辛苦了", "麻烦你了", "太感谢了", "不好意思", "非常感谢",
        "帮忙", "支持", "理解", "关心", "提醒", "分享", "照顾"
    ],
    "对不起": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "我错了", "原谅我好不好", "别生气了", "不是故意的", "让你难过了", "下次注意",
        "真的抱歉", "非常抱歉", "不好意思", "打扰了", "麻烦你了", "是我不对", "别生我气"
    ],
    "不好意思": [
        "呀", "啊", "打扰了", "麻烦你了", "久等了", "来晚了", "刚看到", "没注意",
        "我忘了", "实在抱歉", "真不好意思", "请问", "借过一下", "耽误你时间了",
        "刚才在忙", "没接到电话", "回晚了", "发错了", "看错了", "老板", "老师", "朋友"
    ],
    "没关系": [
        "呀", "啊", "的", "别在意", "没事的", "不用客气", "不用道歉", "下次注意就好",
        "理解", "不着急", "慢慢来", "小事一桩", "没啥事", "别放在心上", "我没生气",
        "真的没事", "没事儿", "别多想", "好了好了", "宝宝", "老婆", "老公", "朋友"
    ],
    "想你了": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "亲爱的", "怎么办", "好想见你", "什么时候见面", "你在干嘛", "抱抱", "么么哒",
        "超级想你", "特别想你", "天天想你", "梦里都是你", "快回来吧", "爱你"
    ],
    "好的": [
        "呀", "啊", "没问题", "谢谢", "知道了", "收到", "明白", "辛苦了", "一会儿见",
        "明天见", "马上去", "我看看", "这就去", "交给我吧", "放心吧", "听你的",
        "可以", "行", "嗯嗯", "那先这样", "有事再联系", "拜拜", "晚安", "老板"
    ],
    "知道": [
        "了", "吗", "呀", "啊", "呢", "的", "怎么", "哪里", "什么时候", "为什么",
        "这件事", "这个", "那个", "结果", "原因", "情况", "答案", "是谁", "在哪",
        "就好", "就行", "吧", "没", "啦", "怎么弄", "怎么办", "多少钱", "怎么回事"
    ],
    "真的": [
        "吗", "假的", "很", "太", "好", "棒", "厉害", "喜欢", "开心", "不错",
        "辛苦了", "谢谢", "抱歉", "对不起", "不好意思", "没关系", "没事", "可以",
        "很好", "很棒", "特别", "非常", "超级", "好累", "好难", "绝了", "无语", "服了"
    ],
    "正好": [
        "呀", "啊", "呢", "我也在", "我有空", "我也想", "顺路", "合适", "赶上", "遇到",
        "碰到", "看到", "想到", "需要", "想要", "一起", "可以", "方便", "有时间",
        "在家", "附近", "路过", "回来", "出门", "下班", "吃饭", "聊聊"
    ],
    "为什么": [
        "呀", "啊", "呢", "会这样", "不说话", "不理我", "不行", "不可以", "要这样",
        "这么说", "这么做", "没告诉我", "这么晚", "不早说", "突然", "总是", "一直",
        "没有", "不能", "不是", "不去", "不吃", "不睡", "不开心", "生气", "哭了"
    ],
    "什么时候": [
        "呀", "啊", "呢", "回来", "有空", "见面", "出发", "开始", "结束", "吃饭",
        "下班", "放假", "回家", "睡觉", "起床", "发工资", "到货", "去", "来", "能好",
        "方便", "合适", "有时间", "给我", "发货", "考试"
    ],
    "在哪里": [
        "呀", "啊", "呢", "买的", "吃的", "拍的", "玩的", "上班", "住", "见面",
        "等你", "我去找你", "发定位", "发个位置", "远不远", "怎么走", "方便吗",
        "附近", "旁边", "家里", "公司", "学校", "地铁站", "商场", "餐厅"
    ],
    "我": [
        "们", "的", "想", "要", "在", "去", "也", "就", "不", "没", "知道", "觉得",
        "喜欢", "爱", "可以", "已经", "真的", "还是", "但是", "现在", "今天", "明天",
        "刚才", "马上", "一会儿", "先", "再", "都", "还", "挺", "很", "太", "有点",
        "没事", "来了", "到了", "好了", "懂了", "明白了", "知道了", "回来", "回去"
    ],
    "你": [
        "们", "的", "好", "在", "去", "想", "要", "说", "看", "吃", "睡", "忙",
        "怎么了", "在干嘛", "吃饭了吗", "睡了吗", "没事吧", "知道吗", "觉得呢",
        "喜欢", "可以", "真棒", "真厉害", "太好了", "辛苦了", "注意安全", "早点休息",
        "别着急", "慢慢来", "有空吗", "在哪", "什么时候", "为什么", "今天", "明天"
    ],
    "今天": [
        "天气", "怎么样", "真好", "好热", "好冷", "下雨了", "开心", "好累", "上班",
        "休息", "放假", "周末", "加班", "回家", "吃饭", "晚上", "中午", "早上", "下午",
        "有空吗", "忙吗", "干嘛", "去哪", "吃什么", "买了", "看了", "去了", "做了"
    ],
    "明天": [
        "见", "天气", "早上", "中午", "下午", "晚上", "上班", "休息", "放假", "周末",
        "去", "来", "有空吗", "忙吗", "干嘛", "吃什么", "几点", "出发", "开始", "考试",
        "开会", "出差", "回家", "一起", "再说", "再聊", "联系", "记得", "别忘了"
    ],
    "最近": [
        "怎么样", "忙吗", "还好吗", "好累", "挺好的", "有点忙", "一直在", "在看", "在玩",
        "天气", "太热了", "太冷了", "经常", "好像", "打算", "准备", "有空吗", "出来聚聚",
        "瘦了", "胖了", "熬夜", "失眠", "休息", "上班", "工作", "生活", "身体", "心情"
    ],
}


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

    def add_word(word, tokens, freq, max_len=6):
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

    # 1. 仅加载《通用规范汉字表》8105 标准常用字（清理 41448 生僻/古籍字）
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

    # 2. 全面收录现代日常词汇：base 全量现代词 + tencent 现代口语高频词 + ext 经过滤的日常扩展词
    #    同时继续剔除 41448 古籍生僻字、公司机构后缀、化学药剂名与古代官职，确保日常词语全覆盖且不杂乱
    daily_sources = [
        (os.path.join(cn_dir, "base.dict.yaml"), "base"),
        (os.path.join(cn_dir, "ext.dict.yaml"), "ext"),
        (os.path.join(cn_dir, "tencent.dict.yaml"), "tencent"),
    ]

    for path, source_kind in daily_sources:
        if not os.path.exists(path):
            continue
        bname = os.path.basename(path)
        print(f"[build_dicts] Parsing daily-balanced dict: {bname}")
        for line in iter_dict_yaml(path):
            parts = line.split("\t")
            word = parts[0].strip()
            max_wlen = 6 if source_kind == "base" else 5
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

            # 平衡过滤阈值：保留全部常用日常词（不再误删 100~500 频次的现代口语词），仅筛除极冷门噪声
            if source_kind == "tencent":
                min_f = 100 if len(word) <= 3 else (250 if len(word) == 4 else 800)
                if freq < min_f:
                    filtered_out_count += 1
                    continue
                # 给 tencent 现代口语 2~3 字词保底基础权重
                if len(word) <= 3:
                    freq = max(freq, 220)
            elif source_kind == "ext":
                min_f = 80 if len(word) <= 3 else 200
                if freq < min_f:
                    filtered_out_count += 1
                    continue
            else:
                # base.dict.yaml 是现代汉语最核心词库，全部 2~4 字词保留，仅轻滤 5~6 字低频长词
                if len(word) >= 5 and freq < 50:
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
                add_word(word, tokens, freq, max_len=6)

    # 3. 注入大幅扩充的现代日常生活打字用词与口语短句（允许 2~7 字日常表达）
    for rank_idx, (w, py_str) in enumerate(CHAT_HIGH_FREQ_BOOST):
        tokens = normalize_pinyin_tokens(py_str)
        if len(tokens) == len(w):
            boost_freq = 700000 - rank_idx * 400
            add_word(w, tokens, boost_freq, max_len=7)
            phrase_freq_all[w] = max(phrase_freq_all[w], boost_freq)
            for ch, tk in zip(w, tokens):
                if ch not in char_py_best:
                    char_py_best[ch] = (50, tk)

    for prev, nexts in CONVERSATIONAL_BOOST.items():
        for w in [prev] + nexts:
            if not CJK_RE.match(w) or len(w) > 7:
                continue
            phrase_freq_all[w] = max(phrase_freq_all[w], 15000)
            if w in existing_word_py:
                add_word(w, existing_word_py[w], 30000, max_len=7)
            else:
                inferred = [char_py_best[c][1] for c in w if c in char_py_best]
                if len(inferred) == len(w):
                    add_word(w, inferred, 30000, max_len=7)

    print(
        f"[build_dicts] Cleaned daily entries={len(words_map)}, phrases={len(phrase_freq_all)}, "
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
    conn.commit()
    cur.execute("VACUUM")
    conn.close()

    size_mb = os.path.getsize(db_path) / (1024 * 1024)
    print(f"[build_dicts] Built clean daily pinyin.db: {len(selected)} entries ({size_mb:.2f} MB)")


def write_predict_db(phrase_freq_all):
    os.makedirs(ASSETS_DIR, exist_ok=True)
    db_path = os.path.join(ASSETS_DIR, "predict.db")
    if os.path.exists(db_path):
        os.remove(db_path)

    bigrams = collections.defaultdict(lambda: collections.defaultdict(int))

    for phrase, freq in phrase_freq_all.items():
        L = len(phrase)
        if L < 2 or L > 7:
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

        if L >= 4:
            for i in range(1, L - 2):
                prev2 = phrase[i:i + 2]
                nxt2 = phrase[i + 2:]
                if 1 <= len(nxt2) <= 3:
                    bigrams[prev2][nxt2] += max(1, base_w // 2)

    for prev, next_list in CONVERSATIONAL_BOOST.items():
        total = len(next_list)
        for idx, nxt in enumerate(next_list):
            score = 2000000 + (total - idx) * 10000
            if score > bigrams[prev][nxt]:
                bigrams[prev][nxt] = score

    all_rows = []
    prev_scores = []
    for prev, nxt_dict in bigrams.items():
        top_score = max(nxt_dict.values())
        priority = (
            top_score
            + (1000000 if len(prev) == 1 else 0)
            + (5000000 if prev in CONVERSATIONAL_BOOST else 0)
        )
        prev_scores.append((priority, prev))
    prev_scores.sort(key=lambda x: x[0], reverse=True)

    for _, prev in prev_scores:
        nxt_dict = bigrams[prev]
        top_items = sorted(nxt_dict.items(), key=lambda x: x[1], reverse=True)[:MAX_PREDICT_PER_PREV]
        for nxt, w in top_items:
            all_rows.append((prev, nxt, int(w)))
        if len(all_rows) >= MAX_PREDICT_TOTAL:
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
    cur.executemany(
        "INSERT INTO bigrams (prev, next, weight) VALUES (?, ?, ?)",
        all_rows,
    )
    cur.execute("CREATE INDEX idx_prev ON bigrams(prev, weight DESC)")
    conn.commit()
    cur.execute("VACUUM")
    conn.close()

    size_mb = os.path.getsize(db_path) / (1024 * 1024)
    print(f"[build_dicts] Built clean daily predict.db: {len(all_rows)} pairs across {len(prev_scores)} prefixes ({size_mb:.2f} MB)")


def main():
    ensure_rime_ice()
    words_map, phrase_freq_all = parse_all_dicts()
    write_pinyin_db(words_map)
    write_predict_db(phrase_freq_all)
    print("[build_dicts] Done!")


if __name__ == "__main__":
    main()
