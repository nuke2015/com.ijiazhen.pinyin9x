# -*- coding: utf-8 -*-
"""
supplement_lexicon.py — 补充 merged_lexicon_formatted.txt 的高频常用词与词频
=====================================================================
背景：该表 62.9 万词中绝大多数频率被统一记为 1200，导致「你好」「恭喜发财」
      等超高频常用词要么缺失、要么频率过低在候选里被压住打不出来。

做法（幂等，可重复运行）：
  1. 对内置高频词清单，用 pypinyin 生成拼音（多音字取最常用读音）；
  2. 词表中缺失的词 → 新增；
  3. 已存在但频率低于目标档位的词 → 提升频率（保留原拼音，仅改频率）；
  4. 原子写回，保留头部注释与原有词形顺序，新增词追加在末尾。

用法：python -X utf8 tools/supplement_lexicon.py [--dry-run]
"""
import os, sys
from pypinyin import lazy_pinyin, Style

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LEX = os.path.join(ROOT, 'tools', 'merged_lexicon_formatted.txt')
DRY_RUN = '--dry-run' in sys.argv

# 频率档位：远高于默认 1200，确保高频词在候选与拼音组合排序中靠前
TIER_FREQ = {1: 800000, 2: 200000, 3: 30000}

# 高频补充词清单，按重要程度分档
GROUPS = [
    # 第 1 档：最核心的问候、致谢、祝福、礼貌用语
    (1, """你好 您好 大家好 早上好 中午好 晚上好 下午好 早安 晚安 再见 拜拜
    谢谢 谢谢你 多谢 非常感谢 不客气 不用谢 没关系 对不起 抱歉 不好意思 打扰了 辛苦了 劳驾
    恭喜 恭喜发财 新年快乐 生日快乐 节日快乐 春节快乐 万事如意 心想事成 身体健康 阖家欢乐
    合家欢乐 工作顺利 事业顺利 财源广进 年年有余 吉祥如意 一路顺风 一路平安 开业大吉
    新婚快乐 百年好合 早生贵子 步步高升 大吉大利 恭喜恭喜 好久不见 请多关照
    请问 请进 请坐 稍等 稍等一下 麻烦了 知道了 明白了 没问题 好的""".split()),
    # 第 2 档：高频日常应答、疑问、寒暄
    (2, """好呀 好啊 行 可以 不用 不要 是的 不是 对 嗯 哦
    我错了 确实 算了 随便 都行 还行 不错 一般 吃饭了吗 吃了吗 吃了没 去哪儿 去哪 干嘛呢 在吗
    是什么 为什么 怎么办 怎么样 在哪里 在哪儿 多少钱 几点的 现在几点 今天几号 星期几
    有没有 是不是 能不能 可不可以 怎么样啊 好不好 行不行
    最近好吗 最近怎么样 吃过饭了吗 忙不忙 辛苦啦 谢谢啦 麻烦你了 不好意思啊""".split()),
    # 第 3 档：生活服务、职业、场景、常用口语
    (3, """上班 下班 吃饭 睡觉 喝水 洗澡 买菜 做饭 洗碗 扫地 打扫 洗衣服 晾衣服
    代驾 月嫂 保姆 护工 家政 育儿嫂 请月嫂 请保姆 找家政 生孩子 坐月子 满月
    看医生 挂号 吃药 量体温 打针 住院 体检 产检 请假 加班 开会 出差 发工资 交房租 签合同
    工资 薪水 合同 地址 电话 手机号 微信 支付宝 转账 发红包 收红包 扫码 付款 结账
    打车 叫车 外卖 点外卖 快递 取快递 寄快递 超市 菜市场 医院 学校 公司 单位 银行 酒店 机场 火车站
    地铁 公交 高铁 飞机 车票 订票 订酒店 旅游 度假 拍照 合影
    喜欢 讨厌 开心 高兴 难过 生气 害怕 担心 累 困 饿 渴 忙 热 冷 疼 舒服
    漂亮 帅气 可爱 聪明 厉害 很棒 不错呀 真好 太好了 加油 努力 坚持
    爸爸 妈妈 爸妈 老公 老婆 儿子 女儿 爷爷 奶奶 外公 外婆 哥哥 姐姐 弟弟 妹妹
    老师 同学 朋友 同事 老板 客户 医生 护士 司机 师傅 服务员""".split()),
]


def to_pinyin(word):
    return ''.join(lazy_pinyin(word, style=Style.NORMAL))


def build_supplement():
    supp = {}
    for tier, words in GROUPS:
        for w in words:
            w = w.strip()
            if not w or w in supp:
                continue
            py = to_pinyin(w)
            if not py or not all('a' <= c <= 'z' for c in py):
                print('  跳过（拼音异常）: %s -> %s' % (w, py))
                continue
            supp[w] = (py, TIER_FREQ[tier])
    return supp


def main():
    supp = build_supplement()
    header, order, data = [], [], {}
    with open(LEX, encoding='utf-8') as f:
        for line in f:
            s = line.rstrip('\r\n')
            if not s.strip():
                continue
            if s.startswith('#'):
                header.append(s)
                continue
            parts = s.split('|')
            if len(parts) != 3:
                continue
            w, py, freq = parts
            if w in data:
                continue
            order.append(w)
            data[w] = (py, freq)

    added, upgraded = [], []
    for w, (py, freq) in supp.items():
        if w not in data:
            order.append(w)
            data[w] = (py, str(freq))
            added.append((w, freq))
        else:
            try:
                old = int(data[w][1])
            except ValueError:
                old = 0
            if old < freq:
                data[w] = (data[w][0], str(freq))  # 保留原拼音，仅提频
                upgraded.append((w, old, freq))

    print('原词表: %d 词形' % (len(order) - len(added)))
    print('补充清单: %d 词 → 新增 %d，提频 %d' % (len(supp), len(added), len(upgraded)))
    print('新增词:', ' '.join(w for w, _ in added))
    if upgraded:
        print('提频样例:', ', '.join('%s %d→%d' % x for x in upgraded[:15]) +
              (' ...' if len(upgraded) > 15 else ''))

    if DRY_RUN:
        print('[dry-run] 未写入文件')
        return

    tmp = LEX + '.tmp'
    with open(tmp, 'w', encoding='utf-8', newline='\n') as f:
        for h in header:
            f.write(h + '\n')
        for w in order:
            py, freq = data[w]
            f.write('%s|%s|%s\n' % (w, py, freq))
    os.replace(tmp, LEX)
    print('已写回 %s（共 %d 词形）' % (LEX, len(order)))


if __name__ == '__main__':
    main()
