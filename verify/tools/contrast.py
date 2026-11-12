#!/usr/bin/env python3
"""色票對比度檢查（WCAG 2.x）：把畫面上實際用到的「文字／圖示 × 底色」組合逐一算出對比，低於門檻就失敗。
門檻：一般文字 4.5:1；大字（≥ 18sp，或 ≥ 14sp 粗體）與圖示／元件邊框 3:1。
只讀 res/values/colors.xml，不需要任何 Android 工具。"""
import os, re, sys
import xml.etree.ElementTree as ET

ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'app', 'src', 'main', 'res'))
colors = {}
for el in ET.parse(ROOT + '/values/colors.xml').getroot():
    if el.tag == 'color':
        h = el.text.strip().lstrip('#')
        if len(h) == 8:
            h = h[2:]
        colors[el.get('name')] = tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))

def lin(c):
    c /= 255.0
    return c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4
def lum(rgb):
    r, g, b = (lin(x) for x in rgb)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
def ratio(a, b):
    la, lb = lum(colors[a]), lum(colors[b])
    hi, lo = max(la, lb), min(la, lb)
    return (hi + 0.05) / (lo + 0.05)

TEXT, LARGE = 4.5, 3.0
# (前景, 背景, 門檻, 說明)
PAIRS = [
    ('text_primary', 'dark_bg', TEXT, '主要文字／背景'),
    ('text_primary', 'card_bg', TEXT, '主要文字／卡片'),
    ('text_primary', 'surface_raised', TEXT, '按鈕文字／一般按鈕底'),
    ('text_primary', 'chip_bg', TEXT, '標籤文字'),
    ('text_secondary', 'dark_bg', TEXT, '次要文字／背景（列表資訊列）'),
    ('text_secondary', 'card_bg', TEXT, '次要文字／卡片（檔案大小、日期）'),
    ('text_secondary', 'surface_raised', TEXT, '次要文字／按鈕底'),
    ('text_secondary', 'chip_bg', TEXT, '「環境」標籤'),
    ('text_tertiary', 'dark_bg', TEXT, '第三階文字（版本、空狀態）'),
    ('text_tertiary', 'card_bg', TEXT, '第三階文字／卡片（輸入提示）'),
    ('teal_200', 'dark_bg', TEXT, '強調色文字／背景'),
    ('teal_200', 'card_bg', TEXT, '強調色文字／卡片（串流位址）'),
    ('teal_200', 'accent_dim', TEXT, '分段按鈕選中：文字／底色'),
    ('teal_200', 'chip_bg', TEXT, '「通話」標籤'),
    ('purple_200', 'chip_bg', TEXT, '「重點」標籤'),
    ('purple_200', 'card_bg', TEXT, '暫停狀態文字、對話框按鈕文字（colorPrimary）／卡片'),
    ('purple_200', 'dark_bg', TEXT, '對話框按鈕文字（colorPrimary）／背景'),
    ('black', 'teal_200', TEXT, '主要動作按鈕（播放）：文字／底色'),
    ('white', 'red_btn', TEXT, '開始錄音按鈕：文字／底色'),
    ('red', 'card_bg', LARGE, '「錄音中」狀態字（28sp 粗體＝大字）'),
    ('green', 'card_bg', LARGE, '「待命」狀態字（28sp 粗體＝大字）'),
    ('red', 'surface_raised', LARGE, '停止鈕的紅色方塊圖示／按鈕底（圖形 3:1）'),
    ('amber', 'amber_dim', TEXT, '「待發布」標記'),
    ('text_primary', 'card_bg', TEXT, '播放器／對話框文字'),
    ('toggle_stroke_off', 'dark_bg', LARGE, '未選中分段按鈕的邊框（元件邊界 3:1）'),
    ('teal_200', 'dark_bg', LARGE, '選中分段按鈕的邊框'),
]
bad = 0
for fg, bg, need, why in PAIRS:
    r = ratio(fg, bg)
    ok = r >= need
    bad += (not ok)
    print('%s %5.2f:1（需 %.1f）  %-18s on %-16s %s' % ('✓' if ok else '✗', r, need, fg, bg, why))
print('\n共 %d 組，不合格 %d 組' % (len(PAIRS), bad))
sys.exit(1 if bad else 0)
