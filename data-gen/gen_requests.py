# -*- coding: utf-8 -*-
"""
压测请求分布生成器（配合演示手册 3.2 节使用）
============================================
从 generated/seckill_item.csv 读取某一场秒杀活动的 SKU，生成两套压测请求：
  - 倾斜（Zipf 幂律）：热点 SKU 被反复命中，用于验证"热点打满单节点"
  - 均匀（uniform）  ：每个 SKU 请求量接近，作为对照组

输出 CSV 列：user_id,sku_id,activity_id
JMeter 通过 CSV Data Set Config 读取，wrk2 通过 lua 脚本逐行读取。

用法：
  python gen_requests.py --data <generated目录> --activity 1 --dist zipf    --alpha 1.2 --n 200000 --out hot.csv
  python gen_requests.py --data <generated目录> --activity 1 --dist uniform --n 200000 --out uniform.csv
"""
import argparse

import numpy as np
import pandas as pd


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, help="generated 目录（含 seckill_item.csv）")
    ap.add_argument("--activity", type=int, default=1, help="秒杀活动 ID")
    ap.add_argument("--dist", choices=["zipf", "uniform"], default="zipf")
    ap.add_argument("--alpha", type=float, default=1.2, help="Zipf 系数（越大越倾斜）")
    ap.add_argument("--n", type=int, default=200000, help="请求条数")
    ap.add_argument("--users", type=int, default=500000, help="用户 ID 上限")
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    rng = np.random.default_rng(args.seed)
    items = pd.read_csv(f"{args.data}/seckill_item.csv")
    skus = items.loc[items["activity_id"] == args.activity, "sku_id"].to_numpy()
    if len(skus) == 0:
        raise SystemExit(f"活动 {args.activity} 没有 SKU，请检查 seckill_item.csv")

    if args.dist == "zipf":
        # 离散 Zipf：权重 1/rank^alpha，CDF 采样（rank 越小越热）
        w = np.arange(1, len(skus) + 1, dtype=np.float64) ** (-args.alpha)
        cdf = np.cumsum(w) / np.sum(w)
        idx = np.searchsorted(cdf, rng.random(args.n))
    else:
        idx = rng.integers(0, len(skus), size=args.n)

    df = pd.DataFrame({
        "user_id": rng.integers(1, args.users + 1, size=args.n),
        "sku_id": skus[idx],
        "activity_id": args.activity,
    })
    df.to_csv(args.out, index=False, encoding="utf-8")

    # 输出分布摘要，方便演示时直接引用"Top1 SKU 占 X%"
    counts = df["sku_id"].value_counts()
    top1 = counts.iloc[0] / args.n
    top20pct = counts.iloc[:max(1, len(counts) // 5)].sum() / args.n
    print(f"已生成 {args.out}：{args.n:,} 条，分布={args.dist}"
          f"{', alpha=' + str(args.alpha) if args.dist == 'zipf' else ''}")
    print(f"  最热 SKU 占比 {top1:.1%} | Top20% SKU 合计占比 {top20pct:.1%} | 覆盖 SKU {len(counts)}")


if __name__ == "__main__":
    main()
