# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this module.

## 模块定位

`waynboot-message-consumer` 是三个可独立部署应用之一（主类 `com.wayn.MessageApplication`，端口 85，`server.shutdown=graceful`），职责是**纯消息适配层**：监听 RabbitMQ 队列（拓扑由 `waynboot-message-core` 声明），把消息体转发为对 `waynboot-mobile-api` 的 HTTP 回调。本模块**不依赖任何 domain 模块、不写业务逻辑**——下单、关单、发邮件的实际处理都在 mobile-api 侧的 domain 服务中完成。

依赖（见 `pom.xml`）：`waynboot-message-core`（拓扑 + 常量 + `OrderDTO`）、`waynboot-data-redis`（`RedisCache` + `RedisKeyEnum` 消费幂等标记）、`spring-boot-starter-web` / `aop` / `data-redis` / `amqp`、`spring-retry`（`@Retryable`，主类 `@EnableRetry` 开启）、fastjson、commons-lang3 / collections4。

## 常用命令

```bash
# 运行本模块全部测试（仓库根目录执行）
mvn test -pl waynboot-message/waynboot-message-consumer

# 启动本应用（前置：MySQL / Redis / RabbitMQ 中间件，见根 CLAUDE.md）
mvn -pl waynboot-message/waynboot-message-consumer spring-boot:run
```

## 包结构与职责

```
com.wayn.MessageApplication       应用入口：@SpringBootApplication + @EnableRetry（端口 85）
support/     消费模板与确认支撑：AbstractSingleMessageConsumer / MessageConsumerSupport /
             MessageConsumedMarkException
order/       订单类消费者：OrderPayConsumer / OrderDelayConsumer /
             SeckillOrderConsumer / SeckillOrderDelayConsumer
mail/        EmailSendConsumer
client/mobile/  MobileApi（接口 + @Retryable 声明）与 MobileApiImpl（HTTP 回调实现）
config/      RestTemplateConfig（连接/读取超时各 10 秒）
```

## 核心链路

### 单条消费模板（support/AbstractSingleMessageConsumer）

所有消费者继承该模板，只实现三个抽象方法（`consumerName()` / `redisKeyEnum()` / `handle(body)`），`@RabbitListener` 入口方法只调 `consume(channel, message)`。模板固化流程：

```text
解析消息体(msgId) → Redis 查重：已消费则直接 ack 跳过
                → handle(body) 业务回调（唯一可变步骤）
                → 先 basicAck 再写 Redis 幂等标记（标记失败只记告警，不再 nack）
   handle 抛异常 → basicNack(requeue=false)，交给 broker 死信/丢弃策略
```

- 幂等 ID（`MessageConsumerSupport.resolveMessageId`）优先级：header `spring_returned_message_correlation` > `messageId` > `deliveryTag`（仅当前 channel 内稳定，兜底防日志/Key 为空）。生产端 outbox relay 投递时 `setMessageId(messageKey)`，因此正常消息的幂等 ID 即本地消息 `messageKey`（如 `ORDER_SUBMIT:<orderSn>`），跨重投稳定
- **先 ack 后写标记**：避免"标记已写但 ack 失败"导致消息丢失；标记写入失败抛 `MessageConsumedMarkException`，模板只记错误日志（此时不能再 nack 已确认的 deliveryTag）
- 消费幂等标记（RedisKeyEnum，60 秒过期）按消费者区分：`ORDER_CONSUMER_MAP` / `UNPAID_ORDER_CONSUMER_MAP` / `SECKILL_ORDER_CONSUMER_MAP` / `SECKILL_UNPAID_ORDER_CONSUMER_MAP` / `EMAIL_CONSUMER_MAP`。**60 秒过期是尽力去重**，超过窗口的重投重复最终靠 mobile 侧幂等（下单查重 Key、关单条件更新）兜底，不能把本标记当作强幂等保证

### 消费者 ↔ 队列 ↔ 回调映射

| 消费者 | 队列（MQConstants） | 幂等 Key | 回调（MobileApi） | 回调 payload 契约 |
|---|---|---|---|---|
| `OrderPayConsumer` | `ORDER_DIRECT_QUEUE` | `ORDER_CONSUMER_MAP` | `submitOrder` | multipart `order` 字段 → `notifyUrl` |
| `OrderDelayConsumer` | `ORDER_DELAY_QUEUE` | `UNPAID_ORDER_CONSUMER_MAP` | `unpaidOrder` | multipart `orderSn` → `notifyUrl` |
| `SeckillOrderConsumer` | `SECKILL_ORDER_DIRECT_QUEUE` | `SECKILL_ORDER_CONSUMER_MAP` | `submitSeckillOrder` | multipart `order` → `notifyUrl` |
| `SeckillOrderDelayConsumer` | `SECKILL_ORDER_DELAY_QUEUE` | `SECKILL_UNPAID_ORDER_CONSUMER_MAP` | `unpaidSeckillOrder` | multipart `orderSn` → `notifyUrl` |
| `EmailSendConsumer` | `EMAIL_DIRECT_QUEUE` | `EMAIL_CONSUMER_MAP` | `sendEmail` | multipart `subject`/`content`/`tos` → `notifyUrl` |

- `notifyUrl` 由生产端（domain-trade 的 `OrderSubmitMessageSupport` / `SeckillOrderMessageSupport`）写入消息体，路径为 `WaynConfig.getMobileUrl()` + 回调路径（`/callback/order/submit`、`/callback/order/unpaid`、`/callback/seckill/order/submit`、`/callback/seckill/order/unpaid`、`/callback/email`），mobile-api 对应控制器在 `controller/callback/` 包
- 关单消息体只带 `orderSn`：消费端需回查订单状态，不能信任过期快照
- 延迟关单的延迟时长由生产端写入 `MessageProperties.delayMillis`，本模块不做任何延迟配置

### HTTP 回调（client/mobile/MobileApiImpl）

- 统一 `@Retryable(maxAttempts = 3, backoff = @Backoff(delay = 2000L, multiplier = 1.5))`，回调异常即触发重试（重试由 spring-retry 在主类 `@EnableRetry` 下生效）
- 成功判定：HTTP 200 且响应 JSON `code == MQConstants.RESULT_SUCCESS_CODE(200)`，否则抛异常进入 nack 流程
- 消息体解析为 `JSONObject`，`notifyUrl` 为空直接抛异常

## 关键不变量（修改前必须遵守）

1. 消费者只做"监听 → 转发回调"，**禁止在本模块引入订单、库存、支付等业务逻辑或 domain 依赖**
2. 新增消费者必须继承 `AbstractSingleMessageConsumer` 并复用模板的幂等 / ack / nack 流程，禁止自行写 `basicAck` / `basicNack` / 独立幂等判断
3. 队列名一律引用 `MQConstants`（定义在 message-core），禁止硬编码字符串
4. 回调契约（payload 字段、notifyUrl 路径）与 mobile-api `controller/callback/` 及 domain-trade 消息生产端三方一致，改动需两端同步
5. 失败策略是 `nack(requeue=false)`：有死信配置的队列（order / seckill order direct）进 `dl-queue`；**延迟队列没有死信配置，关单消息消费失败会被直接丢弃**——改动失败处理前先确认目标队列是否挂了死信
6. 不要提交 `application-dev.yml` 等本地环境配置（.githooks/pre-commit 会拦截）

## 测试

- 测试类 4 个（Mockito 纯单元测试，不依赖真实中间件）：`MessageConsumerTemplateTest`（模板三态：重复 ack、成功 ack+标记、标记失败不 nack）、`OrderPayConsumerTest`（重复 / 成功 / 失败 nack 三态）、`EmailSendConsumerTest`（msgId 维度幂等隔离）、`MobileApiImplTest`（submitOrder 回调参数还原）
- 新增消费者至少补"重复消息跳过 + 成功消费标记"两条模板测试，参考现有 `*ConsumerTest`
- 涉及 `RedisKeyEnum` / `RedisCache` 用 Mockito mock，不要起真实 Redis

## 已知问题（改动时注意，不要顺手扩大范围）

- `MobileApi` 接口与 `MobileApiImpl` 实现上重复声明 `@Retryable`（接口方法 + 实现方法各一份），且 `submitOrder` 只在实现类声明——功能不受影响，清理时统一收敛到一处
- 消费幂等标记 60 秒过期与 mobile 侧幂等是两套机制，排查重复消费时先确认哪一层兜底
- 延迟关单队列无死信：消费失败消息被丢弃且无补偿消费，只能靠 `OrderDelayConsumer` 的错误日志告警人工跟进，是否要给延迟队列挂死信属于待决策事项
