#!/usr/bin/env python3
"""每次 CI 构建成功后，往 feed.xml 追加一条带唯一 id 的 Atom entry。

为什么不用 GitHub 原生 releases.atom：本项目 Release tag 固定为 latest，
--clobber 只覆盖资产，feed 永远只有一条 entry 且 id 不变，阅读器按 id 去重后
不会推新提醒。这里自己维护 feed，每条构建一个新 id，订阅即可收到提醒。

从环境变量读取（由 build.yml 传入）：
  FEED_NAME / APK_URL / RUN_NUMBER / COMMIT_SHA / COMMIT_MSG
输出：仓库根目录 feed.xml
"""
import os
import re
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

NS = "http://www.w3.org/2005/Atom"
ATOM = "http://www.w3.org/2005/Atom"
ET.register_namespace("", ATOM)

ROOT = Path(__file__).resolve().parent.parent
FEED = ROOT / "feed.xml"

name = os.environ.get("FEED_NAME", "幻屏")
apk_url = os.environ.get("APK_URL", "")
run = os.environ.get("RUN_NUMBER", "0")
sha = os.environ.get("COMMIT_SHA", "")
msg = (os.environ.get("COMMIT_MSG", "").strip().splitlines() or [""])[0][:120]

now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
# 用 run number + sha 保证全局唯一，阅读器不会把它和旧条目合并
key = os.environ.get("FEED_KEY", "build")
entry_id = f"tag:lancast,2026:build/{key}/{run}/{sha[:12] or 'local'}"
title = f"{name} · 新构建 #{run}"
feed_id = f"tag:lancast,2026:feed/{key}"

# 读已有 feed（存在则复用，不存在则新建）
if FEED.exists():
    try:
        tree = ET.parse(FEED)
        root = tree.getroot()
    except ET.ParseError:
        root = ET.Element(f"{{{ATOM}}}feed")
        tree = ET.ElementTree(root)
else:
    root = ET.Element(f"{{{ATOM}}}feed")
    tree = ET.ElementTree(root)

def set_text(parent, tag, text):
    el = parent.find(f"{{{ATOM}}}{tag}")
    if el is None:
        el = ET.SubElement(parent, f"{{{ATOM}}}{tag}")
    el.text = text
    return el

set_text(root, "id", feed_id)
set_text(root, "title", f"{name} · 构建更新")
set_text(root, "updated", now)
set_text(root, "subtitle", "每次 CI 构建完成追加一条；APK 直链固定，覆盖安装即可")
self_link = None
for l in root.findall(f"{{{ATOM}}}link"):
    if l.get("rel") == "self":
        self_link = l
if self_link is None:
    self_link = ET.SubElement(root, f"{{{ATOM}}}link")
    self_link.set("rel", "self")
self_link.set("type", "application/atom+xml")
self_link.set("href", os.environ.get("FEED_URL", "") or "feed.xml")

# 幂等：同一 run 重跑不重复追加
existing = [e for e in root.findall(f"{{{ATOM}}}entry")
            if (e.findtext(f"{{{ATOM}}}id") or "") == entry_id]
if not existing:
    e = ET.Element(f"{{{ATOM}}}entry")
    ET.SubElement(e, f"{{{ATOM}}}id").text = entry_id
    ET.SubElement(e, f"{{{ATOM}}}title").text = title
    ET.SubElement(e, f"{{{ATOM}}}updated").text = now
    ET.SubElement(e, f"{{{ATOM}}}published").text = now
    if apk_url:
        l = ET.SubElement(e, f"{{{ATOM}}}link")
        l.set("href", apk_url)
        l.set("rel", "alternate")
        l.set("type", "application/vnd.android.package-archive")
    author = ET.SubElement(e, f"{{{ATOM}}}author")
    ET.SubElement(author, f"{{{ATOM}}}name").text = "幻屏 CI"
    summary = f"构建 #{run} 完成"
    if msg:
        summary += f" · {msg}"
    if sha:
        summary += f" · {sha[:12]}"
    summary += " · 下载直链不变，直接覆盖安装"
    ET.SubElement(e, f"{{{ATOM}}}summary").text = summary
    root.append(e)

# 只留最近 20 条，控制文件大小
entries = root.findall(f"{{{ATOM}}}entry")
if len(entries) > 20:
    for old in entries[:-20]:
        root.remove(old)

ET.indent(tree, space="  ")
tree.write(FEED, encoding="utf-8", xml_declaration=True)
print("wrote", FEED, "entries:", len(root.findall(f"{{{ATOM}}}entry")), "new:", not existing)
