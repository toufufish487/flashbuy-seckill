# -*- coding: utf-8 -*-
"""
生成结果校验器：对 generated 目录做交付前体检
  1) 各文件行数与体积复核
  2) orders.csv 的 order_no 全局严格单调递增校验（单调键证据）
  3) 快照 JSONL 可解析性与字节长度分位（大 value 证据）
  4) 行为日志 Top1% SKU 流量占比（热点 Key 证据）
  5) 抽样打印真实记录，便于人工核对

用法：python verify_data.py --data <generated目录>
"""
import argparse
import json
import os

import numpy as np
import pandas as pd


def count_lines(path):
    """流式统计数据行数（不含表头）。"""
    with open(path, "rb") as f:
        return sum(1 for _ in f) - 1


def check_monotonic(path):
    """逐行检查 order_no 是否严格递增，返回 (行数, 是否单调, 首末 order_no, 时间跨度)。"""
    prev, n, first, last = -1, 0, None, None
    first_time = last_time = None
    with open(path, encoding="utf-8") as f:
        f.readline()  # 表头
        for line in f:
            parts = line.split(",", 1)
            no = int(parts[0])
            if no <= prev:
                return n, False, first, last, (first_time, last_time)
            prev = no
            if first is None:
                first = no
                first_time = line.rsplit(",", 1)[-1].strip()
            last = no
            last_time = line.rsplit(",", 1)[-1].strip()
            n += 1
    return n, True, first, last, (first_time, last_time)


def check_snapshots(path, sample=50000):
    """抽样解析快照 JSONL，统计 raw_text / 整体字节长度分位，验证大 value 分布。"""
    sizes, raw_sizes, bad = [], [], 0
    with open(path, encoding="utf-8") as f:
        for i, line in enumerate(f):
            if i >= sample:
                break
            try:
                obj = json.loads(line)
                raw_sizes.append(len(obj.get("raw_text", "").encode("utf-8")))
                sizes.append(len(line.encode("utf-8")))
            except Exception:
                bad += 1
    arr = np.array(sizes)
    raw = np.array(raw_sizes)
    return {
        "sampled": len(sizes), "unparsable": bad,
        "doc_bytes_p50": int(np.percentile(arr, 50)),
        "doc_bytes_p99": int(np.percentile(arr, 99)),
        "doc_bytes_max": int(arr.max()),
        "raw_text_p50": int(np.percentile(raw, 50)),
        "raw_text_p99": int(np.percentile(raw, 99)),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True)
    args = ap.parse_args()
    d = args.data

    print("=" * 62)
    print("1) 文件清单与行数")
    total = 0
    for name in sorted(os.listdir(d)):
        if not name.endswith((".csv", ".jsonl")):
            continue
        p = os.path.join(d, name)
        n = count_lines(p) if name.endswith(".csv") else sum(1 for _ in open(p, encoding="utf-8"))
        total += n
        print(f"   {name:26s} {n:>10,} 行  {os.path.getsize(p) / 1048576:9.1f} MB")
    print(f"   {'合计':26s} {total:>10,} 行")

    print("=" * 62)
    print("2) order_no 单调性校验（orders.csv 全量扫描）")
    n, ok, first, last, (t0, t1) = check_monotonic(os.path.join(d, "orders.csv"))
    print(f"   订单 {n:,} 条 | 严格单调递增: {'✅ 是' if ok else '❌ 否'}")
    print(f"   首单 {first} @ {t0}")
    print(f"   末单 {last} @ {t1}")

    print("=" * 62)
    print("3) 快照大 value 分布（抽样 5 万条）")
    snap = check_snapshots(os.path.join(d, "order_snapshot.jsonl"))
    for k, v in snap.items():
        print(f"   {k}: {v:,}" if isinstance(v, int) else f"   {k}: {v}")

    print("=" * 62)
    print("4) 热点 Key：行为日志 Top1% SKU 流量占比")
    beh = pd.read_csv(os.path.join(d, "user_behavior.csv"), usecols=["sku_id"])
    top = beh["sku_id"].value_counts()
    k = max(1, int(len(top) * 0.01))
    print(f"   被访问 SKU 数 {len(top):,} | Top1%（{k} 个）SKU 占比 {top.iloc[:k].sum() / len(beh):.1%}")
    print(f"   最热 SKU {int(top.index[0])} 被访问 {int(top.iloc[0]):,} 次")

    print("=" * 62)
    print("5) 记录抽样")
    print("   orders.csv 前 2 行：")
    with open(os.path.join(d, "orders.csv"), encoding="utf-8") as f:
        for line in list(f)[:3]:
            print("   " + line.strip())
    print("   order_snapshot.jsonl 首条（截断 raw_text）：")
    with open(os.path.join(d, "order_snapshot.jsonl"), encoding="utf-8") as f:
        obj = json.loads(f.readline())
        obj["raw_text"] = obj["raw_text"][:60] + " ...(截断)"
        print("   " + json.dumps(obj, ensure_ascii=False)[:600])


if __name__ == "__main__":
    main()
