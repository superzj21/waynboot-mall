# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this module.

## 模块定位

`waynboot-message-core` 是 MQ 基础设施库模块（无独立 `*Application`、无 `application.yml`），只做三件事：

1. 声明 RabbitMQ 拓扑（队列 / 交换机 / 绑定）——集中在 `config` 包 4 个配置类
2. 提供两个 `RabbitTemplate` Bean（普通 + 延迟），并统一 confirm / returns 回调
3. 收敛跨模块契约：队列 / 交换机 / 路由键名称常量（`MQConstants`）、下单消息传输 DTO（`OrderDTO`）

生产端是 `waynboot-domain-trade`（消息先写本地消息表，由 outbox relay 投递），消费端是 `waynboot-message-consumer`（`@RabbitListener` 监听）。依赖方（见各模块 `pom.xml`）：`waynboot-common`、`waynboot-domain-api`、`waynboot-domain-trade`、`waynboot-domain-inventory`、`waynboot-domain-goods`、`waynboot-mobile-api`、`waynboot-message-consumer`，版本统一由根 pom `dependencyManagement` 管理。

**Bean 生效方式**：本模块没有 `META-INF/spring` 自动装配，配置类被加载完全依赖三个入口应用（`AdminApplication` / `MobileApplication` / `MessageApplication`，`@SpringBootApplication` 均位于 `com.wayn` 包根）的组件扫描。

## 包结构与职责

```
config/      BusinessRabbitConfig / DeadLetterRabbitMqConfig / DelayRabbitMqConfig / RabbitTemplateConfig
constant/    MQConstants：全部队列 / 交换机 / 路由键 / 死信名称常量
dto/         OrderDTO：下单消息传输对象（跨 domain-trade ↔ mobile-api ↔ consumer 契约）
```

## MQ 拓扑总览

| 队列 | 交换机 | 路由键 | 死信 | 消费方（message-consumer） | 用途 |
|---|---|---|---|---|---|
| `email_direct_queue` | `email_direct_exchange`（direct） | `email_direct_routing` | 无 | `EmailSendConsumer` | 异步发送邮件 |
| `order_direct_queue` | `order_direct_exchange`（direct） | `order_direct_routing` | dl-topic-exchange / dl-routing-key | `OrderPayConsumer` | 支付订单消息 |
| `seckill_order_direct_queue` | `seckill_order_direct_exchange`（direct） | `seckill_order_direct_routing` | dl-topic-exchange / dl-routing-key | `SeckillOrderConsumer` | 秒杀异步落单 |
| `order_delay_queue` | `order_delay_exchange`（x-delayed-message） | `order_delay_routing` | 无 | `OrderDelayConsumer` | 普通订单未支付延迟关单 |
| `seckill_order_delay_queue` | `order_delay_exchange`（x-delayed-message） | `seckill_order_delay_routing` | 无 | `SeckillOrderDelayConsumer` | 秒杀 60 秒未支付延迟关单 |
| `dl-queue` | `dl-topic-exchange`（topic） | `dl-routing-key` | - | **无消费者** | 死信汇集队列 |

设计要点：

- 秒杀队列（direct + delay）与普通订单队列**物理隔离**，避免活动高峰阻塞普通下单 / 关单消费，也便于活动期间单独扩容消费者
- 死信交换机由 `DeadLetterRabbitMqConfig` 声明；`order_direct_queue` 和 `seckill_order_direct_queue` 通过 `x-dead-letter-exchange` / `x-dead-letter-routing-key` 参数挂接
- 延迟队列本身**没有**死信配置

## 配置类说明

### BusinessRabbitConfig

声明业务队列 / 交换机 / 绑定。队列 `Queue` 构造使用 `(name, durable=true, exclusive=false, autoDelete=false, args)`，订单类队列 args 中挂死信交换机与路由键。新增普通业务队列在此声明。

### DeadLetterRabbitMqConfig

声明死信 topic 交换机 `dl-topic-exchange`、队列 `dl-queue` 及绑定。**仓库内没有任何消费者监听 `dl-queue`**——死信只进不出，队列堆积就是故障信号，是运维检查点（治理侧如需人工重投，从该队列消费或由 `LocalMessageCompensationService` 处理，不要在本模块加消费者）。

### DelayRabbitMqConfig

- `order_delay_exchange` 是 `CustomExchange`，type 为 `x-delayed-message`，参数 `x-delayed-type=direct`——**依赖 RabbitMQ 安装 `rabbitmq_delayed_message_exchange` 插件**（本地启动前置中间件之一），插件缺失时启动或投递会报错
- 延迟队列与延迟交换机的绑定**必须使用 `.noargs()`**（`CustomExchange` 绑定要求），新增延迟绑定时照抄现有写法
- 延迟时长由生产端通过 `messageProperties.setDelayLong(millis)` 逐条指定，本模块不定义默认延迟

### RabbitTemplateConfig

- `rabbitTemplate`：`setMandatory(true)`（强制触发 return 回调）
- `delayRabbitTemplate`：供延迟消息投递，生产端用 `@Qualifier("delayRabbitTemplate")` 注入（参考 `SeckillOrderMessageSupport`）；未设置 mandatory
- 两个模板的 confirm / returns 回调**只打日志，不做可靠性补偿**——可靠投递由 `waynboot-domain-trade` 的本地消息表 outbox（relay 重试）兜底。不要在本模块引入重试 / 补偿 / 落库逻辑
- Bean 名覆盖了 Spring Boot 自动装配的同名 `RabbitTemplate`，依赖方按类型注入即可

## 关键不变量（修改前必须遵守）

1. 队列 / 交换机 / 路由键名称**唯一来源是 `MQConstants`**，任何地方（含生产端、消费端、测试）禁止硬编码字符串
2. 本模块只声明拓扑和模板，**不写消费逻辑**（消费者在 message-consumer）、**不写业务逻辑**（投递编排在 domain-trade）
3. 延迟交换机绑定必须 `.noargs()`；所有延迟消息依赖 RabbitMQ delayed-message 插件
4. 可靠投递、重试、补偿统一由 domain-trade outbox 体系负责，模板回调保持"只记日志"的定位
5. 新增队列按"常量 → 拓扑声明 → 消费端监听 → 生产端投递"四步走，拓扑变更需在 PR 中说明对生产端 / 消费端及 RabbitMQ 声明的同步影响

## 已知问题（改动时注意，不要顺手扩大范围）

- `waynboot-domain-trade` 的 `IMailServiceImpl.sendEmail` 硬编码了 `"email_direct_exchange"` / `"email_direct_routing"` 字符串，绕过了 `MQConstants`——违反不变量 1，属于 domain-trade 侧的修复项
- `OrderDTO` 字段 `OrderSn` 首字母大写不符合命名规范；JSON 序列化字段名即 `OrderSn`，生产端（`OrderSubmitMessageSupport` 序列化）与消费端（mobile-api `SubmitOrderController` 反序列化）已按此契约工作。**改名是跨模块契约变更**，需两端同步并评估兼容性
- `DeadLetterRabbitMqConfig` 的 Bean 方法名 `BindingDlQueueAndExchange` 首字母大写不符合规范（不影响功能）
- `dl-queue` 无消费者，死信持续堆积需人工关注

## 常见改动模式

- **新增普通业务队列**：`MQConstants` 加 3 个常量 → `BusinessRabbitConfig` 声明 queue/exchange/binding（决定是否挂死信）→ `waynboot-message-consumer` 加 `@RabbitListener(queues = MQConstants.X)` 消费者 → domain-trade 经 outbox 投递
- **新增延迟队列**：`MQConstants` 加常量 → `DelayRabbitMqConfig` 声明队列并用 `.noargs()` 绑定到 `order_delay_exchange` → 消费端监听 → 生产端 `@Qualifier("delayRabbitTemplate")` 注入并在发送时 `setDelayLong(millis)`
- **验证方式**：本模块没有测试类。改动后编译本模块及依赖方：`mvn -pl waynboot-message/waynboot-message-core -am test`；拓扑变更需启动 `MessageApplication` 验证队列 / 交换机声明成功（插件缺失、绑定参数错误都会在启动期暴露）
