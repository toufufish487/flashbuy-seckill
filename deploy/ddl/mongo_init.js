// =====================================================================
// MongoDB 初始化（mongosh 执行）
// 包含两部分：
//   A. 业务集合：order_snapshot（M1 快照）/ product_detail（M2 图文）
//   B. 分片对比实验集合：snap_hashed vs snap_range（E2 均匀 vs 单调键）
// 用法：
//   mongosh "mongodb://localhost:27017" mongo_init.js        // 业务集合
//   mongosh "mongodb://localhost:27017" --eval "load('mongo_init.js')"  // 同上
// 注意：分片相关命令必须在 mongos 上执行，不能在 config/shard 节点执行。
// =====================================================================

use seckill;

// ---------------- A. 业务集合 ----------------

// 订单快照：大 value 主战场（P50≈3.6KB / P99≈43KB / Max≈203KB）
db.createCollection("order_snapshot");
db.order_snapshot.createIndex({ order_no: 1 }, { unique: true, name: "uk_order_no" });
db.order_snapshot.createIndex({ user_id: 1, "create_time": -1 }, { name: "idx_user_time" });
db.order_snapshot.createIndex({ activity_id: 1 }, { name: "idx_activity" });

// 商品图文详情（M2 回源，变长嵌套字段）
db.createCollection("product_detail");
db.product_detail.createIndex({ sku_id: 1 }, { unique: true, name: "uk_sku" });

// ---------------- B. 分片对比实验 ----------------
// 同一份快照数据导入两个集合，唯一变量是分片键：
//   snap_hashed：_id hashed      → chunk 均匀散布（均匀组）
//   snap_range ：order_no range  → 单调键，写入集中在末位 chunk（倾斜组）
// 演示：db.snap_range.getShardDistribution() 对比两者 chunk 分布

sh.enableSharding("seckill");

db.createCollection("snap_hashed");
sh.shardCollection("seckill.snap_hashed", { _id: "hashed" });
db.snap_hashed.createIndex({ order_no: 1 });

db.createCollection("snap_range");
sh.shardCollection("seckill.snap_range", { order_no: 1 });
// range 分片键本身即单调 order_no，无需再建索引

print("MongoDB 初始化完成：order_snapshot / product_detail / snap_hashed / snap_range");
