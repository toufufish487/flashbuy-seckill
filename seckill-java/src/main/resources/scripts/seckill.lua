--[[
  秒杀原子扣减脚本（单次 EVALSHA 完成「去重 + 限购 + 扣库存」）

  KEYS[1] 库存 key      seckill:stock:{activityId}:{skuId}
  KEYS[2] 限购 key      seckill:user:{activityId}:{skuId}:{userId}
  KEYS[3] 去重 key      seckill:req:{requestId}

  ARGV[1] 限购 key TTL（毫秒）
  ARGV[2] 去重 key TTL（毫秒）

  返回值（负数一律表示失败，且保证失败时没有任何副作用）：
     1  成功
    -1  已售罄
    -2  该用户已抢到（限购）
    -3  重复请求
    -4  库存未预热

  为什么必须放在 Lua 里：
    "先 GET 再 DECR" 在 Java 侧执行时，两步之间会有其它请求插进来，
    导致 100 件库存卖出 130 单。Lua 在 Redis 单线程内原子执行，
    三个判断与两次写入之间不可能被打断。
--]]

-- 1) 请求去重：前端网络重试、用户连点都会产生同一 requestId
if redis.call('EXISTS', KEYS[3]) == 1 then
    return -3
end

-- 2) 限购：同一用户在同一场次对同一 SKU 只能成交一次
if redis.call('EXISTS', KEYS[2]) == 1 then
    return -2
end

-- 3) 库存判断：key 不存在说明还没预热，不能当作 0 处理
local stock = redis.call('GET', KEYS[1])
if stock == false then
    return -4
end
if tonumber(stock) <= 0 then
    return -1
end

-- 4) 落账：扣库存 + 写限购 + 写去重，三步同处一个原子操作内
redis.call('DECR', KEYS[1])
redis.call('SET', KEYS[2], '1', 'PX', ARGV[1])
redis.call('SET', KEYS[3], '1', 'PX', ARGV[2])

return 1
