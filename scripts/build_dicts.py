#!/usr/bin/env python3
"""
在 GitHub Actions 打包阶段自动运行：
1. 拉取开源雾凇拼音 (iDvel/rime-ice) 全量中文词库（8105单字 + base + ext + tencent 口语词库）
2. 生成离线只读 SQLite 拼音/简拼数据库: app/src/main/assets/pinyin.db
3. 对全量几十万中文多字词进行词素切分 + 融合全场景中文高频下文联想，生成 30+ 候选联想库: app/src/main/assets/predict.db
"""

import collections
import glob
import os
import re
import shutil
import sqlite3
import subprocess
import sys

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
ASSETS_DIR = os.path.join(ROOT_DIR, "app", "src", "main", "assets")
TMP_REPO = os.environ.get("RIME_ICE_DIR", "/tmp/rime-ice")

CJK_RE = re.compile(r"^[\u4e00-\u9fff]+$")
PINYIN_TOKEN_RE = re.compile(r"^[a-z]+$")

# 控制打包体积与查询速度的上限（覆盖全量常用汉字与高频词，总大小约 40-55MB）
MAX_PINYIN_ENTRIES = 260000
MAX_PREDICT_PER_PREV = 45
MAX_PREDICT_TOTAL = 650000

# 通用高覆盖中文聊天与日常表达增强层（补充纯词典切分覆盖不到的跨词自然对话衔接）
CONVERSATIONAL_BOOST = {
    "怎么了": [
        "呀", "啊", "呢", "嘛", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥",
        "妹妹", "弟弟", "小可爱", "亲爱的", "宝", "亲", "朋友", "兄弟", "姐妹", "傻瓜",
        "笨蛋", "乖", "发生什么事了", "没事吧", "不开心吗", "怎么回事", "哪里不舒服",
        "跟我说说", "别难过", "出什么事了", "突然这么说", "心情不好吗", "谁惹你了",
        "别着急", "慢慢说", "我在呢", "怎么啦", "还好吗", "别哭"
    ],
    "怎么啦": [
        "呀", "啊", "呢", "宝宝", "宝贝", "老婆", "老公", "姐姐", "小可爱", "亲爱的",
        "没事吧", "发生什么了", "不开心吗", "跟我说说", "别难过", "我在呢", "怎么回事",
        "谁惹你了", "哪里不舒服", "还好吗", "别着急", "慢慢说", "宝", "乖", "媳妇",
        "哥哥", "妹妹", "弟弟", "朋友", "兄弟", "姐妹", "别哭"
    ],
    "在干嘛": [
        "呢", "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥",
        "小可爱", "亲爱的", "忙吗", "吃饭了吗", "睡了吗", "在忙什么", "无聊吗",
        "出来玩吗", "有空吗", "想你了", "在家吗", "上班吗", "看剧吗", "打游戏吗",
        "休息了吗", "朋友", "兄弟", "姐妹", "宝", "亲", "发呆吗", "还没睡吗"
    ],
    "你好": [
        "呀", "啊", "请问", "很高兴认识你", "在吗", "方便吗", "打扰一下", "老板",
        "老师", "朋友", "美女", "帅哥", "姐姐", "哥哥", "师傅", "同学", "请问一下",
        "我想问一下", "麻烦问一下", "有空吗", "最近怎么样", "好久不见", "辛苦了",
        "谢谢", "欢迎", "请进", "请坐", "这边请", "请稍等", "没问题", "好的"
    ],
    "早安": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "亲爱的", "朋友", "起床了吗", "睡得好吗", "记得吃早饭", "新的一天", "加油",
        "开心每一天", "今天也要加油", "天气真好", "上班了吗", "早呀", "醒了吗",
        "吃早餐了吗", "元气满满", "祝你开心", "顺顺利利", "平安喜乐", "宝", "乖"
    ],
    "晚安": [
        "呀", "啊", "好梦", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥",
        "小可爱", "亲爱的", "早点睡", "别熬夜", "梦里见", "明天见", "盖好被子",
        "做个好梦", "睡个好觉", "辛苦一天了", "好好休息", "爱你", "么么哒", "抱抱",
        "明天聊", "早点休息", "别玩手机了", "快睡吧", "朋友", "宝", "乖"
    ],
    "吃饭了吗": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "吃的什么", "饿不饿", "去吃点东西", "记得按时吃饭", "别饿着", "我刚吃完",
        "还没吃呢", "一起吃吗", "点外卖了吗", "自己做的吗", "好吃吗", "吃饱了吗",
        "多吃点", "朋友", "兄弟", "亲爱的", "妈", "爸", "宝", "乖"
    ],
    "谢谢": [
        "你", "啦", "呀", "啊", "老板", "老师", "姐姐", "哥哥", "师傅", "朋友",
        "兄弟", "姐妹", "大家", "各位", "辛苦了", "麻烦你了", "太感谢了", "不好意思",
        "非常感谢", "多谢", "感谢", "帮忙", "支持", "理解", "关心", "提醒", "分享",
        "招待", "照顾", "配合", "您的", "你的"
    ],
    "对不起": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "我错了", "原谅我好不好", "别生气了", "不是故意的", "让你难过了", "下次注意",
        "真的抱歉", "非常抱歉", "不好意思", "打扰了", "麻烦你了", "是我不对", "别生我气",
        "给你道歉", "怪我", "我的错", "没注意", "忘了", "来晚了", "朋友", "亲爱的"
    ],
    "不好意思": [
        "呀", "啊", "打扰了", "麻烦你了", "久等了", "来晚了", "刚看到", "没注意",
        "我忘了", "实在抱歉", "真不好意思", "请问", "借过一下", "耽误你时间了",
        "刚才在忙", "没接到电话", "回晚了", "发错了", "看错了", "听错了", "写错了",
        "老板", "老师", "朋友", "姐姐", "哥哥", "师傅", "谢谢", "理解一下", "下次注意"
    ],
    "没关系": [
        "呀", "啊", "的", "别在意", "没事的", "不用客气", "不用道歉", "下次注意就好",
        "理解", "不着急", "慢慢来", "小事一桩", "没啥事", "别放在心上", "我没生气",
        "真的没事", "没事儿", "别多想", "好了好了", "宝宝", "宝贝", "老婆", "老公",
        "姐姐", "哥哥", "朋友", "兄弟", "姐妹", "没事", "好的", "嗯嗯"
    ],
    "想你了": [
        "呀", "啊", "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "小可爱",
        "亲爱的", "怎么办", "好想见你", "什么时候见面", "你在干嘛", "抱抱", "么么哒",
        "超级想你", "特别想你", "天天想你", "梦里都是你", "我想你了", "你想我了吗",
        "快回来吧", "好想抱抱你", "宝", "乖", "真的好想你", "随时联系", "爱你"
    ],
    "好的": [
        "呀", "啊", "没问题", "谢谢", "知道了", "收到", "明白", "辛苦了", "一会儿见",
        "明天见", "马上去", "我看看", "这就去", "交给我吧", "放心吧", "听你的",
        "可以", "行", "嗯嗯", "那先这样", "有事再联系", "拜拜", "晚安", "老板",
        "老师", "姐姐", "哥哥", "宝宝", "老婆", "老公", "朋友", "兄弟"
    ],
    "真的吗": [
        "呀", "啊", "我不信", "太好了", "不会吧", "真的假的", "太棒了", "好厉害",
        "你别骗我", "认真的吗", "确定吗", "什么时候", "在哪里", "怎么回事", "太惊喜了",
        "不敢相信", "居然是真的", "厉害了", "牛啊", "可以啊", "不错啊", "太赞了",
        "宝宝", "老婆", "老公", "姐姐", "哥哥", "朋友", "兄弟", "姐妹", "哇"
    ],
    "为什么": [
        "呀", "啊", "呢", "会这样", "不说话", "不理我", "不行", "不可以", "要这样",
        "这么说", "这么做", "没告诉我", "这么晚", "不早说", "突然", "总是", "一直",
        "没有", "不能", "不是", "不去", "不吃", "不睡", "不开心", "生气", "哭了",
        "会", "要", "不", "没", "还", "都"
    ],
    "什么时候": [
        "呀", "啊", "呢", "回来", "有空", "见面", "出发", "开始", "结束", "吃饭",
        "下班", "放假", "回家", "睡觉", "起床", "发工资", "到货", "去", "来", "能好",
        "方便", "合适", "有时间", "给我", "发货", "开播", "上映", "考试", "毕业", "结婚"
    ],
    "在哪里": [
        "呀", "啊", "呢", "买的", "吃的", "拍的", "玩的", "上班", "住", "见面",
        "等你", "我去找你", "发定位", "发个位置", "远不远", "怎么走", "方便吗",
        "现在", "刚刚", "以前", "附近", "旁边", "里面", "外面", "上面", "下面",
        "家里", "公司", "学校", "地铁站", "商场", "餐厅"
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
        "别着急", "慢慢来", "有空吗", "在哪", "什么时候", "为什么", "今天", "明天",
        "现在", "最近", "还好吗", "开心吗", "累不累"
    ],
    "他": [
        "们", "的", "说", "在", "去", "来", "是", "不", "没", "也", "就", "还",
        "已经", "一直", "怎么了", "干嘛呢", "在哪里", "什么时候", "知道", "觉得",
        "喜欢", "想要", "可以", "应该", "可能", "好像", "其实", "真的", "太", "很",
        "非常", "特别", "今天", "明天", "昨天", "现在", "刚才", "马上"
    ],
    "她": [
        "们", "的", "说", "在", "去", "来", "是", "不", "没", "也", "就", "还",
        "已经", "一直", "怎么了", "干嘛呢", "在哪里", "什么时候", "知道", "觉得",
        "喜欢", "想要", "可以", "应该", "可能", "好像", "其实", "真的", "太", "很",
        "漂亮", "可爱", "温柔", "善良", "今天", "明天", "昨天", "现在"
    ],
    "今天": [
        "天气", "怎么样", "真好", "好热", "好冷", "下雨了", "开心", "好累", "上班",
        "休息", "放假", "周末", "加班", "回家", "吃饭", "晚上", "中午", "早上", "下午",
        "有空吗", "忙吗", "干嘛", "去哪", "吃什么", "发生", "遇到", "买了", "看了",
        "去了", "做了", "特别", "非常", "有点", "居然", "终于", "差点"
    ],
    "明天": [
        "见", "天气", "早上", "中午", "下午", "晚上", "上班", "休息", "放假", "周末",
        "去", "来", "有空吗", "忙吗", "干嘛", "吃什么", "几点", "出发", "开始", "考试",
        "开会", "出差", "回家", "一起", "再说", "再聊", "联系", "给你", "我去", "记得",
        "别忘了", "早点起", "应该", "可能", "打算", "计划"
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
    # 把类似 "zèn me le" 或 "zen me le" 规范成纯小写字母序列
    tokens = []
    for raw in py_str.strip().lower().split():
        clean = re.sub(r"[^a-z]", "", raw)
        if clean:
            tokens.append(clean)
    return tokens


def parse_all_dicts():
    cn_dir = os.path.join(TMP_REPO, "cn_dicts")
    # 1. 先解析单字表，建立单字->最高频拼音映射（用于补齐 tencent.dict.yaml 这类无拼音列的大词库）
    char_py_best = {}  # char -> (freq, py)
    single_files = [
        os.path.join(cn_dir, "8105.dict.yaml"),
        os.path.join(cn_dir, "41448.dict.yaml"),
    ]
    # words_map[(word, full_py)] = (initials, freq)
    words_map = {}

    def add_word(word, tokens, freq):
        if not word or not tokens:
            return
        if not CJK_RE.match(word):
            return
        if len(word) > 8:
            return
        full_py = "".join(tokens)
        initials = "".join(t[0] for t in tokens)
        if not full_py or not initials:
            return
        key = (word, full_py)
        prev = words_map.get(key)
        if prev is None or freq > prev[1]:
            words_map[key] = (initials, freq)

    for sf in single_files:
        if not os.path.exists(sf):
            continue
        print(f"[build_dicts] Parsing single chars: {os.path.basename(sf)}")
        for line in iter_dict_yaml(sf):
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
            # 8105 常用字给基础保底权重
            if os.path.basename(sf).startswith("8105"):
                freq = max(freq, 50)
            py = tokens[0]
            add_word(word, tokens, freq)
            cur = char_py_best.get(word)
            if cur is None or freq > cur[0]:
                char_py_best[word] = (freq, py)

    # 2. 解析带准确多音字拼音的词库 (base, ext, others)
    existing_word_py = {}  # word -> tokens (保留 base/ext 的准确多音字标注)
    phrase_freq_all = collections.defaultdict(int)  # word -> max freq (用于构建全量中文联想)

    ordered_files = [
        os.path.join(cn_dir, "base.dict.yaml"),
        os.path.join(cn_dir, "ext.dict.yaml"),
        os.path.join(cn_dir, "tencent.dict.yaml"),
        os.path.join(cn_dir, "others.dict.yaml"),
    ]
    # 兼容仓库中其它新增的 cn_dicts/*.dict.yaml
    for extra in sorted(glob.glob(os.path.join(cn_dir, "*.dict.yaml"))):
        if extra not in single_files and extra not in ordered_files:
            ordered_files.append(extra)

    for path in ordered_files:
        if not os.path.exists(path):
            continue
        bname = os.path.basename(path)
        print(f"[build_dicts] Parsing dict: {bname}")
        is_tencent = "tencent" in bname
        for line in iter_dict_yaml(path):
            parts = line.split("\t")
            word = parts[0].strip()
            if not word or not CJK_RE.match(word) or len(word) > 8:
                continue

            tokens = None
            freq = 100

            if len(parts) >= 3:
                cand_tokens = normalize_pinyin_tokens(parts[1])
                if len(cand_tokens) == len(word):
                    tokens = cand_tokens
                if parts[2].strip().isdigit():
                    freq = int(parts[2].strip())
            elif len(parts) == 2:
                col2 = parts[1].strip()
                if col2.isdigit():
                    # 例如 tencent.dict.yaml: word \t freq
                    freq = int(col2)
                else:
                    cand_tokens = normalize_pinyin_tokens(col2)
                    if len(cand_tokens) == len(word):
                        tokens = cand_tokens
                        freq = 200

            # 记录到全量中文语料词频（用于生成全中文下文联想）
            if len(word) >= 2:
                if freq > phrase_freq_all[word]:
                    phrase_freq_all[word] = freq

            # 补齐无拼音列词条（如 tencent）的拼音，优先复用 base/ext 中已有的多音字注音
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
                # 稍微控制 tencent 极低频长尾词，避免把纯噪声词塞进候选
                if is_tencent and len(word) >= 5 and freq < 50:
                    continue
                add_word(word, tokens, freq)

    # 把 CONVERSATIONAL_BOOST 里的口语词也确保加入拼音库
    for prev, nexts in CONVERSATIONAL_BOOST.items():
        for w in [prev] + nexts:
            if not CJK_RE.match(w) or len(w) > 8:
                continue
            phrase_freq_all[w] = max(phrase_freq_all[w], 5000)
            if w in existing_word_py:
                add_word(w, existing_word_py[w], 8000)
            else:
                inferred = [char_py_best[c][1] for c in w if c in char_py_best]
                if len(inferred) == len(w):
                    add_word(w, inferred, 8000)

    print(f"[build_dicts] Total raw pinyin entries: {len(words_map)}, total phrases for prediction: {len(phrase_freq_all)}")
    return words_map, phrase_freq_all


def write_pinyin_db(words_map):
    os.makedirs(ASSETS_DIR, exist_ok=True)
    db_path = os.path.join(ASSETS_DIR, "pinyin.db")
    if os.path.exists(db_path):
        os.remove(db_path)

    # 保证所有单字 100% 保留，其余多字词按 freq 降序截取到上限
    singles = []
    multis = []
    for (word, full_py), (initials, freq) in words_map.items():
        if len(word) == 1:
            singles.append((word, full_py, initials, freq))
        else:
            multis.append((word, full_py, initials, freq))

    multis.sort(key=lambda x: x[3], reverse=True)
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
            freq INTEGER NOT NULL
        )
    """)
    cur.executemany(
        "INSERT INTO words (word, full_py, initials, freq) VALUES (?, ?, ?, ?)",
        selected,
    )
    cur.execute("CREATE INDEX idx_full_py ON words(full_py, freq DESC)")
    cur.execute("CREATE INDEX idx_initials ON words(initials, freq DESC)")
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

    # 从全量中文几十万词条中切分出所有 prev -> next 关联关系
    # 这样无论用户输入任意汉字、两字词、三字词、四字词，都能立即联想出几十个后续词
    bigrams = collections.defaultdict(lambda: collections.defaultdict(int))

    for phrase, freq in phrase_freq_all.items():
        L = len(phrase)
        if L < 2 or L > 8:
            continue
        base_w = max(1, min(freq, 500000))
        # 对所有合理切分点建立前缀->后缀映射
        max_split = min(4, L - 1)
        for k in range(1, max_split + 1):
            prev = phrase[:k]
            nxt = phrase[k:]
            if not prev or not nxt:
                continue
            # 鼓励 1~3 字自然延续，避免过长冷门后缀排在最前
            bonus = 2 if len(nxt) <= 3 else 1
            bigrams[prev][nxt] += base_w * bonus

        # 对 4~6 字词额外做中部 2 字词衔接（例如 “今天天气真好” -> “天气”->“真好”）
        if L >= 4:
            for i in range(1, L - 2):
                prev2 = phrase[i:i + 2]
                nxt2 = phrase[i + 2:]
                if 1 <= len(nxt2) <= 3:
                    bigrams[prev2][nxt2] += max(1, base_w // 2)

    # 注入高优先级口语聊天增强层
    for prev, next_list in CONVERSATIONAL_BOOST.items():
        total = len(next_list)
        for idx, nxt in enumerate(next_list):
            score = 2000000 + (total - idx) * 10000
            if score > bigrams[prev][nxt]:
                bigrams[prev][nxt] = score

    # 为每个 prev 保留前 MAX_PREDICT_PER_PREV 条最高分联想
    all_rows = []
    # 先对 prev 按总热度排序，保证高频词和全部常见字优先入选
    prev_scores = []
    for prev, nxt_dict in bigrams.items():
        top_score = max(nxt_dict.values())
        # 单字和口语核心词给优先配额
        priority = top_score + (1000000 if len(prev) == 1 else 0) + (5000000 if prev in CONVERSATIONAL_BOOST else 0)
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
    print(f"[build_dicts] Built predict.db: {len(all_rows)} pairs across {len(prev_scores)} prefixes ({size_mb:.2f} MB)")


def main():
    ensure_rime_ice()
    words_map, phrase_freq_all = parse_all_dicts()
    write_pinyin_db(words_map)
    write_predict_db(phrase_freq_all)
    print("[build_dicts] Done!")


if __name__ == "__main__":
    main()
