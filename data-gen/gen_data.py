# -*- coding: utf-8 -*-
"""
data-gen 主生成器
=================
输入：Olist 巴西电商公开数据集 9 张 CSV（作为"真实分布底座"）
输出：约 970 万条业务数据（CSV + JSONL），叠加三类倾斜：
  1) 热点 Key：SKU 采样服从 Zipf 幂律（默认 alpha=1.05，20 万 SKU 下 Top1%≈68%，实测见报告）
  2) 单调键  ：order_no = epoch_ms * 10000 + 同毫秒序号，全局严格单调递增
  3) 大 value ：订单快照 JSONL，raw_text 长度对数正态（目标 P50≈3KB / P99≈48KB / Max 200KB）

真实分布来源（全部从 Olist 实测，不凭空假设）：
  - 商品类目分布、各类目价格经验分布   <- products + order_items
  - 商品重量经验分布                   <- products
  - 订单月度 / 小时分布                <- orders.order_purchase_timestamp
  - 订单状态分布                       <- orders.order_status
  - 客户州分布                         <- customers
  - 卖家集合                           <- sellers
  - 支付方式 / 分期分布                <- payments

说明：Olist 真实"每单件数"均值 1.13，本设计按"大促囤货"场景取均值约 2.29
      （ITEMS_DIST，向多件平移），使总量达到 970 万；可用 --real-items 切回真实分布。

用法：
  python gen_data.py --olist <Olist目录> --out <输出目录> [--smoke] [--real-items] [--seed 42]
"""
import argparse
import json
import os
import time
from datetime import datetime

import numpy as np
import pandas as pd

# ------------------------- 常量与经验分布 -------------------------

BASE_TS = int(datetime(2025, 1, 1).timestamp())   # 订单时间基准：2025 全年
YEAR_DAYS = 365
MONTH_START = np.array([0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334])  # 每月起始日（年内）

# 每单件数分布（大促囤货场景，均值≈2.29；Olist 原始均值 1.13，见 --real-items）
ITEMS_DIST = {1: 0.36, 2: 0.30, 3: 0.16, 4: 0.09, 5: 0.05, 6: 0.04}
# 订单状态：0创建 1支付 2取消 3超时（参考 Olist delivered 占绝对多数）
STATUS_DIST = {1: 0.965, 2: 0.015, 3: 0.012, 0: 0.008}
# 行为类型分布（行业经验漏斗；若后续下载 REES46 可替换为实测比例）
EVENT_DIST = {"view": 0.90, "cart": 0.06, "purchase": 0.02, "seckill_click": 0.02}

# 商品描述段落池：raw_text 由段落池重复拼接而成，避免逐字生成带来的 CPU 开销
PARAGRAPHS = [
    "本商品由平台认证卖家直供，支持七天无理由退换，正品保障，跨境保税仓发货。",
    "精选优质原料，经过多道质检工序，细节做工扎实，适合日常使用与礼赠场景。",
    "包装内含主机一台、说明书一份、保修卡一张及原厂配件，请以实物清单为准。",
    "大促期间订单量较大，仓库将在支付成功后48小时内安排发出，请耐心等待。",
    "温馨提示：因显示器色差与拍摄光线不同，图片与实物可能存在轻微色差。",
    "售后服务：自签收之日起享受12个月质保，非人为损坏可免费维修或更换。",
    "尺码规格详见参数表，下单前请核对型号；如有疑问请联系在线客服咨询。",
    "本商品参与限时闪购活动，活动价数量有限，售完即止，不与其他优惠叠加。",
]
PARA_POOL = "".join(PARAGRAPHS)  # 约 300+ 汉字的素材池，供切片拼接


# ------------------------- Zipf 采样器 -------------------------

class ZipfSampler:
    """离散 Zipf 采样器：对 N 个对象按排名赋权 1/rank^alpha，用 CDF + 二分查找采样。

    采样结果经过一次随机排列映射，使热点 SKU 在 sku_id 空间上随机散布，
    避免"热点全是连号"这种不真实的情况。
    """

    def __init__(self, n, alpha, rng, shuffle=True):
        ranks = np.arange(1, n + 1, dtype=np.float64)
        w = ranks ** (-alpha)
        self.cdf = np.cumsum(w)
        self.cdf /= self.cdf[-1]
        # perm[i] 表示热度排名第 i 的对象实际 id（0 基）
        self.perm = rng.permutation(n) if shuffle else np.arange(n)
        self.rng = rng

    def sample(self, size):
        """返回 size 个对象 id（0 基），热点排名越靠前被采中的概率越大。"""
        u = self.rng.random(size)
        rank_idx = np.searchsorted(self.cdf, u)
        return self.perm[rank_idx]

    def top_share(self, pct=0.01):
        """理论 Top pct 对象的流量占比，用于校准 alpha。"""
        k = max(1, int(len(self.cdf) * pct))
        return float(self.cdf[k - 1])


# ------------------------- 读取 Olist 并构建真实分布 -------------------------

def load_distributions(olist_dir):
    """从 Olist 原始表构建全部经验分布，返回一个分布字典。"""
    print("[1/6] 读取 Olist 原始数据，构建真实分布 ...")
    p = lambda name: os.path.join(olist_dir, name)

    products = pd.read_csv(p("olist_products_dataset.csv"))
    items = pd.read_csv(p("olist_order_items_dataset.csv"))
    orders = pd.read_csv(p("olist_orders_dataset.csv"))
    customers = pd.read_csv(p("olist_customers_dataset.csv"))
    sellers = pd.read_csv(p("olist_sellers_dataset.csv"))
    payments = pd.read_csv(p("olist_order_payments_dataset.csv"))
    trans = pd.read_csv(p("product_category_name_translation.csv"))

    # 类目英文名映射（生成商品标题用）
    cat_en = dict(zip(trans["product_category_name"], trans["product_category_name_english"]))

    # 类目分布：按真实在售商品数占比
    cat_counts = products["product_category_name"].value_counts()
    cats = cat_counts.index.tolist()
    cat_probs = (cat_counts / cat_counts.sum()).to_numpy()

    # 各类目价格经验分布：order_items 关联 products 得到"成交价"（比标价更真实）
    joined = items.merge(products[["product_id", "product_category_name"]], on="product_id", how="left")
    prices_by_cat = {
        cat: grp["price"].to_numpy(dtype=np.float64)
        for cat, grp in joined.groupby("product_category_name")
        if len(grp) >= 5  # 样本太少的类目并入全局分布
    }
    global_prices = items["price"].to_numpy(dtype=np.float64)

    # 商品重量经验分布（去掉缺失）
    weights = products["product_weight_g"].dropna().to_numpy(dtype=np.float64)

    # 订单月度 / 小时分布（真实季节性与昼夜规律）
    ts = pd.to_datetime(orders["order_purchase_timestamp"], errors="coerce").dropna()
    month_probs = ts.dt.month.value_counts(normalize=True).reindex(range(1, 13), fill_value=0).to_numpy()
    month_probs = month_probs / month_probs.sum()
    hour_probs = ts.dt.hour.value_counts(normalize=True).reindex(range(24), fill_value=0).to_numpy()
    hour_probs = hour_probs / hour_probs.sum()

    # 客户州分布、卖家集合、支付分布
    state_probs_map = customers["customer_state"].value_counts(normalize=True)
    pay_type_probs = payments["payment_type"].value_counts(normalize=True)
    installment_arr = payments["payment_installments"].to_numpy()

    # Olist 真实每单件数分布（--real-items 时使用）
    real_items = items.groupby("order_id").size().value_counts(normalize=True)

    dist = {
        "cats": cats, "cat_probs": cat_probs, "cat_en": cat_en,
        "prices_by_cat": prices_by_cat, "global_prices": global_prices,
        "weights": weights,
        "month_probs": month_probs, "hour_probs": hour_probs,
        "states": state_probs_map.index.tolist(), "state_probs": state_probs_map.to_numpy(),
        "seller_ids": sellers["seller_id"].tolist(),
        "pay_types": pay_type_probs.index.tolist(), "pay_type_probs": pay_type_probs.to_numpy(),
        "installments": installment_arr,
        "real_items_keys": real_items.index.to_numpy(), "real_items_probs": real_items.to_numpy(),
    }
    print(f"      类目 {len(cats)} 个 | 价格样本 {len(global_prices):,} 条 | "
          f"卖家 {len(dist['seller_ids']):,} | 订单时间样本 {len(ts):,} 条")
    return dist


# ------------------------- 生成维度表 -------------------------

def gen_products(n, dist, rng, out_dir):
    """生成 20 万 SKU：类目按真实占比，价格按"该类目真实成交价"经验分布采样。"""
    print(f"[2/6] 生成商品 {n:,} 个 ...")
    cat_idx = rng.choice(len(dist["cats"]), size=n, p=dist["cat_probs"])
    cats = np.array(dist["cats"])[cat_idx]

    # 每类目一次性向量化采价，避免逐行调用
    prices = np.empty(n, dtype=np.float64)
    for cat in dist["cats"]:
        mask = cats == cat
        cnt = int(mask.sum())
        if cnt == 0:
            continue
        pool = dist["prices_by_cat"].get(cat, dist["global_prices"])
        # 真实价格 ±5% 抖动，避免与原始价格完全雷同
        prices[mask] = rng.choice(pool, size=cnt) * rng.uniform(0.95, 1.05, size=cnt)

    sellers = rng.choice(dist["seller_ids"], size=n)
    weights = rng.choice(dist["weights"], size=n)
    sku_ids = np.arange(1, n + 1)
    titles = [f"{dist['cat_en'].get(c, 'general')}_{i % 997:03d}" for i, c in enumerate(cats)]

    df = pd.DataFrame({
        "sku_id": sku_ids, "title": titles, "category": cats,
        "price": np.round(prices, 2), "weight_g": weights.astype(int), "seller_id": sellers,
    })
    df.to_csv(os.path.join(out_dir, "product.csv"), index=False, encoding="utf-8", lineterminator="\n")
    return df


def gen_customers(n, dist, rng, out_dir):
    """生成 50 万用户：州分布沿用真实地域分布。"""
    print(f"      生成用户 {n:,} 个 ...")
    df = pd.DataFrame({
        "user_id": np.arange(1, n + 1),
        "state": rng.choice(dist["states"], size=n, p=dist["state_probs"]),
        "register_time": BASE_TS + rng.integers(0, 300 * 86400, size=n),
    })
    df.to_csv(os.path.join(out_dir, "customer.csv"), index=False, encoding="utf-8", lineterminator="\n")


def gen_activities(n_act, n_sku, sku_total, dist, rng, out_dir):
    """生成 500 场秒杀活动（每天 1-2 场，10:00 / 20:00 整点），每场 20 个 SKU。

    返回活动 DataFrame、活动 SKU DataFrame（含库存 100-300）。
    """
    print(f"      生成秒杀活动 {n_act} 场 ...")
    days = np.sort(rng.choice(YEAR_DAYS, size=n_act))          # 活动日均匀分布全年
    hours = np.where(np.arange(n_act) % 2 == 0, 20, 10)        # 整点脉冲：20 点 / 10 点
    act_rows, item_rows = [], []
    for i in range(n_act):
        act_id = i + 1
        start_ts = BASE_TS + int(days[i]) * 86400 + int(hours[i]) * 3600
        skus = rng.choice(sku_total, size=n_sku, replace=False) + 1   # 每场随机选 20 个 SKU
        stocks = rng.integers(100, 301, size=n_sku)                    # 库存 100-300
        act_rows.append((act_id, start_ts, start_ts + 3600))
        for s, st in zip(skus, stocks):
            item_rows.append((act_id, int(s), int(st)))
    act_df = pd.DataFrame(act_rows, columns=["activity_id", "start_ts", "end_ts"])
    item_df = pd.DataFrame(item_rows, columns=["activity_id", "sku_id", "stock"])
    act_df.to_csv(os.path.join(out_dir, "seckill_activity.csv"), index=False, encoding="utf-8", lineterminator="\n")
    item_df.to_csv(os.path.join(out_dir, "seckill_item.csv"), index=False, encoding="utf-8", lineterminator="\n")
    return act_df, item_df


# ------------------------- 核心：订单 / 明细 / 快照 -------------------------

def make_raw_text(target_chars, rng):
    """按目标字符数从素材池拼接商品富文本（近似控制字节长度，最终按实测分位报告）。"""
    start = int(rng.integers(0, len(PARA_POOL)))
    repeated = (PARA_POOL * (target_chars // len(PARA_POOL) + 2))
    return repeated[start:start + target_chars]


def gen_orders(n_normal, act_df, act_item_df, prod_df, dist, zipf, rng, out_dir,
               items_keys, items_probs, snapshot_ratio=0.285):
    """主生成流程：普通单 + 秒杀单 → 按时间排序 → 单调 order_no → 三文件同步写出。

    - 普通单：SKU 从 Zipf 全局采样（热点倾斜），价格取 SKU 自身定价
    - 秒杀单：每场 20 个 SKU 内按 Zipf 分配需求，成交量受库存 cap（不超卖）
    - 快照：全部秒杀单 + 普通单按概率抽样（snapshot_ratio≈40万/140万）
    """
    print("[3/6] 生成订单 / 明细 / 快照（主流程，耗时主要在这里）...")
    price_arr = prod_df["price"].to_numpy(dtype=np.float64)       # sku_id-1 索引
    cat_arr = prod_df["category"].to_numpy()
    seller_arr = prod_df["seller_id"].to_numpy()
    title_arr = prod_df["title"].to_numpy()
    weight_arr = prod_df["weight_g"].to_numpy()                   # 预转数组，避免快照循环内 iloc

    # ---- 普通单字段向量化预生成 ----
    user_ids = rng.integers(1, 500001, size=n_normal)
    months = rng.choice(12, size=n_normal, p=dist["month_probs"])
    days = rng.integers(1, 29, size=n_normal)                     # 1-28 日，规避月份天数差异
    hours = rng.choice(24, size=n_normal, p=dist["hour_probs"])
    secs = rng.integers(0, 3600, size=n_normal)
    day_of_year = MONTH_START[months] + days - 1
    ts_normal = BASE_TS + day_of_year * 86400 + hours * 3600 + secs
    ts_normal_ms = ts_normal * 1000 + rng.integers(0, 1000, size=n_normal)  # 毫秒，用于严格排序
    items_cnt = rng.choice(items_keys, size=n_normal, p=items_probs)
    status_normal = rng.choice(list(STATUS_DIST.keys()), size=n_normal,
                               p=list(STATUS_DIST.values()))
    pay_idx = rng.choice(len(dist["pay_types"]), size=n_normal, p=dist["pay_type_probs"])
    pay_types = np.array(dist["pay_types"])[pay_idx]
    installments = rng.choice(dist["installments"], size=n_normal)

    # 普通单所需全部 SKU 一次性 Zipf 预采（避免逐单调用 numpy，性能关键）
    total_items = int(items_cnt.sum())
    normal_skus = zipf.sample(total_items) + 1                     # 1 基 sku_id

    # ---- 秒杀单：按场生成（需求按 Zipf 分配，成交受库存 cap）----
    sec_ts_ms, sec_user, sec_act, sec_sku = [], [], [], []
    n_acts = len(act_df)
    for i in range(n_acts):
        act_id = int(act_df.iloc[i]["activity_id"])
        start_ts = int(act_df.iloc[i]["start_ts"])
        items = act_item_df[act_item_df["activity_id"] == act_id]
        skus = items["sku_id"].to_numpy()
        stocks = items["stock"].to_numpy()
        # 场内容求：Zipf(20) 分配 1200 个需求（热度越高的 SKU 需求越大）
        local = ZipfSampler(len(skus), 1.0, rng, shuffle=False)
        demand = np.bincount(local.sample(1200), minlength=len(skus))
        sold = np.minimum(demand, stocks)                          # 成交量不超库存 → 不超卖
        for j in range(len(skus)):
            k = int(sold[j])
            if k == 0:
                continue
            # 成交时间集中在活动开始后的指数衰减窗口内（峰值脉冲）
            offsets = np.minimum(rng.exponential(300, size=k).astype(int), 3599)
            ts = (start_ts + offsets) * 1000 + rng.integers(0, 1000, size=k)
            sec_ts_ms.append(ts)
            sec_user.append(rng.integers(1, 500001, size=k))
            sec_act.append(np.full(k, act_id))
            sec_sku.append(np.full(k, skus[j]))
    sec_ts_ms = np.concatenate(sec_ts_ms) if sec_ts_ms else np.array([], dtype=np.int64)
    sec_user = np.concatenate(sec_user) if sec_user else np.array([], dtype=np.int64)
    sec_act = np.concatenate(sec_act) if sec_act else np.array([], dtype=np.int64)
    sec_sku = np.concatenate(sec_sku) if sec_sku else np.array([], dtype=np.int64)
    n_sec = len(sec_ts_ms)
    print(f"      普通单 {n_normal:,} + 秒杀单 {n_sec:,} = {n_normal + n_sec:,}")

    # ---- 合并并按毫秒时间戳排序（order_no 单调的前提）----
    all_ts = np.concatenate([ts_normal_ms, sec_ts_ms])
    order_seq = np.argsort(all_ts, kind="stable")
    all_ts = all_ts[order_seq]
    all_user = np.concatenate([user_ids, sec_user])[order_seq]
    all_act = np.concatenate([np.zeros(n_normal, dtype=np.int64), sec_act])[order_seq]
    all_status = np.concatenate([status_normal, np.ones(n_sec, dtype=int)])[order_seq]
    all_pay = np.concatenate([pay_types, np.array(["credit_card"] * n_sec)])[order_seq]
    all_inst = np.concatenate([installments, np.ones(n_sec, dtype=int)])[order_seq]
    all_items_cnt = np.concatenate([items_cnt, np.ones(n_sec, dtype=int)])[order_seq]
    is_sec = np.concatenate([np.zeros(n_normal, dtype=bool), np.ones(n_sec, dtype=bool)])[order_seq]
    sec_sku_sorted = np.concatenate([np.zeros(n_normal, dtype=np.int64), sec_sku])[order_seq]

    # ---- 逐单写出（订单 / 明细 / 快照三流同步）----
    f_order = open(os.path.join(out_dir, "orders.csv"), "w", encoding="utf-8", newline="")
    f_item = open(os.path.join(out_dir, "order_item.csv"), "w", encoding="utf-8", newline="")
    f_snap = open(os.path.join(out_dir, "order_snapshot.jsonl"), "w", encoding="utf-8")
    f_order.write("order_no,user_id,activity_id,quantity,amount,status,payment_type,installments,create_time\n")
    f_item.write("order_no,item_seq,sku_id,category,price,quantity,freight_value,seller_id\n")

    obuf, ibuf = [], []
    sku_ptr = 0                       # 普通单预采 SKU 数组的游标
    last_ms, seq = -1, 0              # 同毫秒序号，保证 order_no 严格单调
    n_snap = 0
    snap_sizes = []                   # 抽样记录快照字节数（用于分位报告）
    t0 = time.time()
    n_total = len(all_ts)

    for i in range(n_total):
        ts_ms = int(all_ts[i])
        if ts_ms == last_ms:
            seq += 1
        else:
            seq = 0
            last_ms = ts_ms
        order_no = ts_ms * 10000 + seq                            # 单调键：时间戳 + 同毫秒序号
        ts_sec = ts_ms // 1000
        time_str = datetime.fromtimestamp(ts_sec).strftime("%Y-%m-%d %H:%M:%S")
        sec = bool(is_sec[i])

        # 取该单明细 SKU：秒杀单固定 1 个，普通单从预采数组切片
        if sec:
            skus = np.array([sec_sku_sorted[i]])
        else:
            cnt = int(all_items_cnt[i])
            skus = normal_skus[sku_ptr:sku_ptr + cnt]
            sku_ptr += cnt
        prices = np.round(price_arr[skus - 1] * 1.0, 2)
        freights = np.round(rng.uniform(5, 30, size=len(skus)), 2)
        amount = float(np.round(prices.sum() + freights.sum(), 2))

        obuf.append(f"{order_no},{int(all_user[i])},{int(all_act[i])},{len(skus)},{amount:.2f},"
                    f"{int(all_status[i])},{all_pay[i]},{int(all_inst[i])},{time_str}\n")
        for j, s in enumerate(skus):
            ibuf.append(f"{order_no},{j + 1},{int(s)},{cat_arr[s - 1]},{prices[j]:.2f},1,"
                        f"{freights[j]:.2f},{seller_arr[s - 1]}\n")

        # 快照：秒杀单全量 + 普通单抽样（约 40 万）
        if sec or rng.random() < snapshot_ratio:
            items_json = [
                {"sku": int(s), "title": str(title_arr[s - 1]), "category": str(cat_arr[s - 1]),
                 "price": float(prices[j]), "qty": 1,
                 "attrs": {"weight_g": int(weight_arr[s - 1])},
                 "images": [f"https://cdn.example.com/p/{int(s)}/1.jpg"]}
                for j, s in enumerate(skus)
            ]
            # 大 value：raw_text 长度对数正态（P50≈3KB / P99≈48KB，截断 200KB）
            target_kb = min(float(rng.lognormal(mean=1.10, sigma=1.15)), 200.0)
            raw_text = make_raw_text(int(target_kb * 1024 / 3), rng)   # 中文按 3 字节估算
            snap = {
                "order_no": int(order_no),
                "user_id": int(all_user[i]),
                "activity_id": int(all_act[i]),
                "create_time": time_str,
                "status": int(all_status[i]),
                "items": items_json,
                "payment": {"channel": str(all_pay[i]), "installments": int(all_inst[i]),
                            "amount": round(amount, 2)},
                "ext": {"source": "seckill" if sec else "daily",
                        "warehouse": f"WH{int(all_user[i]) % 7}",
                        "risk_level": int(rng.integers(0, 3))},
                "raw_text": raw_text,
            }
            line = json.dumps(snap, ensure_ascii=False)
            f_snap.write(line + "\n")
            n_snap += 1
            if n_snap % 20 == 0:                                   # 抽样 5% 记录长度，控制内存
                snap_sizes.append(len(line.encode("utf-8")))

        if (i + 1) % 10000 == 0:                                   # 每 1 万单 flush 一次
            f_order.writelines(obuf); f_item.writelines(ibuf)
            obuf.clear(); ibuf.clear()
        if (i + 1) % 200000 == 0:
            print(f"      进度 {i + 1:,}/{n_total:,} | 快照 {n_snap:,} | 耗时 {time.time() - t0:.0f}s")

    f_order.writelines(obuf); f_item.writelines(ibuf)
    f_order.close(); f_item.close(); f_snap.close()
    stats = {"orders": n_total, "seckill_orders": n_sec, "order_items": total_items + n_sec,
             "snapshots": n_snap, "snap_size_samples": snap_sizes}
    print(f"      完成：订单 {n_total:,} | 明细 {stats['order_items']:,} | 快照 {n_snap:,} | "
          f"耗时 {time.time() - t0:.0f}s")
    return stats


# ------------------------- 行为日志 -------------------------

def gen_behaviors(n, zipf, rng, out_dir):
    """生成 250 万条行为日志（28 天大促窗口，SKU 同样服从 Zipf 热点）。"""
    print(f"[4/6] 生成行为日志 {n:,} 条 ...")
    start = int(datetime(2025, 11, 1).timestamp())
    ts = start + rng.integers(0, 28 * 86400, size=n)
    skus = zipf.sample(n) + 1
    users = rng.integers(1, 500001, size=n)
    events = rng.choice(list(EVENT_DIST.keys()), size=n, p=list(EVENT_DIST.values()))
    df = pd.DataFrame({
        "event_id": np.arange(1, n + 1),
        "event_time": ts,
        "user_id": users,
        "sku_id": skus,
        "event_type": events,
        "session_id": users * 100000 + rng.integers(0, 99999, size=n),
    })
    df.to_csv(os.path.join(out_dir, "user_behavior.csv"), index=False, encoding="utf-8", lineterminator="\n")
    # 实测 Top1% SKU 的流量占比（验证 Zipf 倾斜是否达标）
    top = pd.Series(skus).value_counts()
    k = max(1, int(len(top) * 0.01))
    share = float(top.iloc[:k].sum() / n)
    return share


# ------------------------- 主入口 -------------------------

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--olist", required=True, help="Olist CSV 所在目录")
    ap.add_argument("--out", required=True, help="输出目录")
    ap.add_argument("--smoke", action="store_true", help="小规模冒烟测试（约 1% 数据量）")
    ap.add_argument("--real-items", action="store_true", help="每单件数使用 Olist 真实分布")
    ap.add_argument("--alpha", type=float, default=1.05, help="Zipf 倾斜系数（默认 1.05）")
    ap.add_argument("--seed", type=int, default=42)
    args = ap.parse_args()

    rng = np.random.default_rng(args.seed)
    os.makedirs(args.out, exist_ok=True)

    # 规模参数（smoke 模式缩小到约 1%，先验证流程再全量跑）
    # 规模说明：普通单 140 万 + 秒杀单约 53 万 = 订单约 193 万；
    # 全量合计约 980 万行，严格落在课程要求的 100 万-1000 万区间内。
    N_SKU, N_USER, N_ORDER, N_BEHAVIOR, N_ACT = (2000, 5000, 20000, 25000, 5) if args.smoke \
        else (200000, 500000, 1400000, 2500000, 500)
    N_ACT_SKU = 20

    dist = load_distributions(args.olist)
    prod_df = gen_products(N_SKU, dist, rng, args.out)
    gen_customers(N_USER, dist, rng, args.out)
    act_df, act_item_df = gen_activities(N_ACT, N_ACT_SKU, N_SKU, dist, rng, args.out)

    zipf = ZipfSampler(N_SKU, args.alpha, rng)
    print(f"      Zipf alpha={args.alpha}，理论 Top1% 流量占比 {zipf.top_share():.1%}")

    items_keys = np.array(list(ITEMS_DIST.keys()))
    items_probs = np.array(list(ITEMS_DIST.values()))
    if args.real_items:
        items_keys, items_probs = dist["real_items_keys"], dist["real_items_probs"]
        items_probs = items_probs / items_probs.sum()

    stats = gen_orders(N_ORDER, act_df, act_item_df, prod_df, dist, zipf, rng, args.out,
                       items_keys, items_probs,
                       snapshot_ratio=0.02 if args.smoke else 0.285)
    top1_share = gen_behaviors(N_BEHAVIOR, zipf, rng, args.out)

    # ---- 数据探视报告：验证三类倾斜是否达标 ----
    print("[5/6] 生成数据探视报告 ...")
    sizes = {}
    for f in os.listdir(args.out):
        fp = os.path.join(args.out, f)
        sizes[f] = {"bytes": os.path.getsize(fp)}
    snap_arr = np.array(stats["snap_size_samples"])
    report = {
        "scale": {"sku": N_SKU, "user": N_USER, "orders": stats["orders"],
                  "order_items": stats["order_items"], "seckill_orders": stats["seckill_orders"],
                  "snapshots": stats["snapshots"], "behaviors": N_BEHAVIOR},
        "total_rows": N_SKU + N_USER + N_ACT + N_ACT * N_ACT_SKU + stats["orders"]
                      + stats["order_items"] + stats["snapshots"] + N_BEHAVIOR,
        "skew": {
            "zipf_alpha": args.alpha,
            "top1pct_sku_traffic_share_measured": round(top1_share, 4),
            "order_no_rule": "epoch_ms * 10000 + seq（全局严格单调递增）",
            "snapshot_bytes_p50": int(np.percentile(snap_arr, 50)),
            "snapshot_bytes_p95": int(np.percentile(snap_arr, 95)),
            "snapshot_bytes_p99": int(np.percentile(snap_arr, 99)),
            "snapshot_bytes_max": int(snap_arr.max()),
        },
        "files": sizes,
    }
    with open(os.path.join(args.out, "profile_report.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=2)

    print("[6/6] 全部完成！")
    print(json.dumps({k: report[k] for k in ("scale", "total_rows", "skew")}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
