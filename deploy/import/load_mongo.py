# -*- coding: utf-8 -*-
"""
MongoDB 快照导入（封装官方 mongoimport，吃 JSONL，无需 pymongo）
================================================================
把 order_snapshot.jsonl（约 93 万文档 / 5.7GB，大 value）导入 MongoDB。

支持三种目标集合：
  order_snapshot —— 业务集合（默认，M1/M3 使用）
  snap_hashed    —— 分片实验：_id hashed（均匀组）
  snap_range     —— 分片实验：order_no range（单调键倾斜组）

前置：先执行 deploy/ddl/mongo_init.js（建索引与分片）

用法（本机装有 mongoimport）：
  python load_mongo.py --data <generated目录> --collection order_snapshot
用法（mongoimport 在 mongos 容器里，通过 stdin 管道，无需挂载目录）：
  python load_mongo.py --data <generated目录> --docker mongo-mongos --collection snap_range
"""
import argparse
import os
import shutil
import subprocess
import sys
import time


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, help="generated 目录")
    ap.add_argument("--file", default="order_snapshot.jsonl")
    ap.add_argument("--uri", default="mongodb://localhost:27017")
    ap.add_argument("--db", default="seckill")
    ap.add_argument("--collection", default="order_snapshot",
                    choices=["order_snapshot", "snap_hashed", "snap_range"])
    ap.add_argument("--workers", type=int, default=8, help="插入并发数")
    ap.add_argument("--docker", default="", help="mongos 容器名（走 stdin 管道导入）")
    args = ap.parse_args()

    path = os.path.join(args.data, args.file)
    if not os.path.exists(path):
        sys.exit(f"文件不存在：{path}")
    size_gb = os.path.getsize(path) / 1024 ** 3
    print(f"导入 {path}（{size_gb:.2f} GB）→ {args.db}.{args.collection}", flush=True)

    base = ["mongoimport", "--db", args.db, "--collection", args.collection,
            "--numInsertionWorkers", str(args.workers)]
    t0 = time.time()

    if args.docker:
        # 容器模式：mongoimport 从 stdin 读，文件经管道送入，避免往容器里拷大文件
        cmd = ["docker", "exec", "-i", args.docker] + base + ["--uri", "mongodb://localhost:27017"]
        print("模式：docker stdin 管道（容器内需已连 mongos）", flush=True)
        with open(path, "rb") as fh:
            proc = subprocess.run(cmd, stdin=fh)
    else:
        if not shutil.which("mongoimport"):
            sys.exit("未找到 mongoimport。请安装 MongoDB Database Tools，"
                     "或改用 --docker <mongos容器名> 走容器导入。")
        cmd = base + ["--uri", args.uri, "--file", path]
        proc = subprocess.run(cmd)

    if proc.returncode != 0:
        sys.exit(f"mongoimport 失败，退出码 {proc.returncode}")
    print(f"完成，耗时 {time.time() - t0:.0f}s。"
          f"校验：mongosh --eval 'db.{args.collection}.countDocuments()'")


if __name__ == "__main__":
    main()
