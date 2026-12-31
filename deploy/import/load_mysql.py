# -*- coding: utf-8 -*-
"""
MySQL 批量导入（LOAD DATA LOCAL INFILE，比逐条 INSERT 快两个数量级）
====================================================================
把 generated/ 下的 CSV 导入 MySQL：
  product(20万) / customer(50万) / seckill_activity(500) /
  seckill_item(1万) / orders(约193万) / order_item(约373万)

前置：
  1) 已执行 deploy/ddl/mysql_schema.sql
  2) MySQL 服务端开启 local_infile：SET GLOBAL local_infile=1;
  3) pip install pymysql

用法：
  python load_mysql.py --data <generated目录> --host 127.0.0.1 --port 3306 \
      --user root --password 123456 [--only orders,order_item]
"""
import argparse
import os
import time

import pymysql

# (CSV 文件名, 目标表, 列映射) —— 顺序即导入顺序（先维度后事实）
TABLES = [
    ("product.csv", "product",
     "(sku_id,title,category,price,weight_g,seller_id)"),
    ("customer.csv", "customer",
     "(user_id,state,register_time)"),
    ("seckill_activity.csv", "seckill_activity",
     "(activity_id,start_ts,end_ts)"),
    ("seckill_item.csv", "seckill_item",
     "(activity_id,sku_id,stock)"),
    ("orders.csv", "orders",
     "(order_no,user_id,activity_id,quantity,amount,status,payment_type,installments,create_time)"),
    ("order_item.csv", "order_item",
     "(order_no,item_seq,sku_id,category,price,quantity,freight_value,seller_id)"),
]


def load_one(cur, csv_path, table, columns):
    """单表导入：LOCAL INFILE + 跳过表头，返回耗时。"""
    # Windows 路径统一为正斜杠，避免 MySQL 把反斜杠当转义
    path = os.path.abspath(csv_path).replace("\\", "/")
    sql = (
        f"LOAD DATA LOCAL INFILE '{path}' INTO TABLE {table} "
        f"CHARACTER SET utf8mb4 "
        f"FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '\"' "
        f"LINES TERMINATED BY '\\n' IGNORE 1 LINES {columns}"
    )
    t0 = time.time()
    affected = cur.execute(sql)
    return affected, time.time() - t0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, help="generated 目录")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=3306)
    ap.add_argument("--user", default="root")
    ap.add_argument("--password", default="123456")
    ap.add_argument("--db", default="seckill")
    ap.add_argument("--only", default="", help="只导入指定表，逗号分隔")
    args = ap.parse_args()

    only = set(args.only.split(",")) if args.only else None
    conn = pymysql.connect(host=args.host, port=args.port, user=args.user,
                           password=args.password, database=args.db,
                           local_infile=1, charset="utf8mb4")
    try:
        with conn.cursor() as cur:
            for filename, table, columns in TABLES:
                if only and table not in only:
                    continue
                path = os.path.join(args.data, filename)
                if not os.path.exists(path):
                    print(f"[跳过] {filename} 不存在")
                    continue
                print(f"[导入] {table} <= {filename} ...", flush=True)
                affected, cost = load_one(cur, path, table, columns)
                conn.commit()
                cur.execute(f"SELECT COUNT(*) FROM {table}")
                total = cur.fetchone()[0]
                print(f"       写入 {affected:,} 行，表内合计 {total:,} 行，耗时 {cost:.1f}s", flush=True)
    finally:
        conn.close()
    print("MySQL 导入完成")


if __name__ == "__main__":
    main()
