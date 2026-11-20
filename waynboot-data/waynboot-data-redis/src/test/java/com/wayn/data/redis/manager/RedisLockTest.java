package com.wayn.data.redis.manager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.ExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Redis 分布式锁单元测试。
 * 通过 Mock RedisTemplate 验证 RedisLock 的加锁、解锁、可重入和看门狗行为。
 * 注意：timeout 参数当前按 ×1000 换算后传给 Lua 的 EXPIRE（EXPIRE 单位为秒），
 * 与类注释"过期时间/分钟"及默认值注释"30 秒"存在单位不一致，测试按现状断言并标注。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RedisLockTest {

    @Mock
    private RedisTemplate<Object, Object> redisTemplate;

    private RedisLock redisLock;

    /**
     * 锁脚本(含续期脚本,同为两个参数)的模拟返回值,默认加锁成功。
     */
    private long lockScriptResult;

    /**
     * 解锁脚本的模拟返回值,默认解锁成功。
     */
    private long unlockScriptResult;

    @BeforeEach
    void setUp() {
        // RedisLock 的 redisTemplate 为 public 字段注入,直接构造后赋值,避免 @InjectMocks 对原生类型字段的注入差异
        redisLock = new RedisLock();
        redisLock.redisTemplate = redisTemplate;
        lockScriptResult = 1L;
        unlockScriptResult = 1L;
        // 加锁/续期均为两个 varargs 参数,按脚本内容区分;续期任务在测试时间窗内不会触发,返回 1 保持运行即可
        doAnswer(invocation -> {
            String scriptText = invocation.getArgument(0, RedisScript.class).getScriptAsString();
            return scriptText.contains("setnx") ? lockScriptResult : 1L;
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(), any());
        // 解锁为一个 varargs 参数
        doAnswer(invocation -> unlockScriptResult)
                .when(redisTemplate).execute(any(RedisScript.class), anyList(), any());
    }

    @AfterEach
    void tearDown() throws Exception {
        // 看门狗是非守护线程的调度线程池,不清理会阻塞测试 JVM 退出;ThreadLocal 状态在同一线程的用例间共享,必须复位
        ExecutorService watchdog = currentWatchdog();
        if (watchdog != null && !watchdog.isShutdown()) {
            watchdog.shutdownNow();
        }
        Field execThreadLocalField = RedisLock.class.getDeclaredField("executorServiceThreadLocal");
        execThreadLocalField.setAccessible(true);
        ((ThreadLocal<?>) execThreadLocalField.get(redisLock)).remove();
        Field nanoThreadLocalField = RedisLock.class.getDeclaredField("stringThreadLocal");
        nanoThreadLocalField.setAccessible(true);
        ((ThreadLocal<?>) nanoThreadLocalField.get(redisLock)).remove();
    }

    /**
     * 加锁成功：使用 SETNX + EXPIRE 的原子 Lua 脚本、默认超时换算值、启动看门狗。
     */
    @Test
    void lock_acquired_usesAtomicSetnxScriptWithDefaultTimeoutAndStartsWatchdog() throws Exception {
        assertTrue(redisLock.lock("order:unpaid:1"));

        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        ArgumentCaptor<Object> valueCaptor = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Object> timeoutCaptor = ArgumentCaptor.forClass(Object.class);
        verify(redisTemplate).execute(scriptCaptor.capture(), anyList(), valueCaptor.capture(), timeoutCaptor.capture());

        String scriptText = scriptCaptor.getValue().getScriptAsString();
        assertTrue(scriptText.contains("setnx"), "加锁必须使用 SETNX 保证互斥");
        assertTrue(scriptText.contains("expire"), "SETNX 与 EXPIRE 必须放在同一 Lua 脚本内原子执行,防止加锁后进程崩溃死锁");
        assertFalse(valueCaptor.getValue().toString().isBlank(), "锁值(nanoId)必须非空");
        // 现状断言:默认 30 按 ×1000 换算为 30000 传给 EXPIRE,注释宣称的"30 秒"与实际单位(秒)不一致,修改换算口径时需同步修正此处
        assertEquals(30000, ((Number) timeoutCaptor.getValue()).intValue());
        assertNotNull(currentWatchdog(), "加锁成功后应启动看门狗续期线程");

        assertTrue(redisLock.unLock("order:unpaid:1"));
    }

    /**
     * 显式传入超时时间：按 timeout × 1000 换算后传给 Lua 脚本。
     */
    @Test
    void lock_withExplicitTimeout_passesTimeoutMultipliedByThousand() {
        assertTrue(redisLock.lock("order:unpaid:1", 2));

        ArgumentCaptor<Object> timeoutCaptor = ArgumentCaptor.forClass(Object.class);
        verify(redisTemplate).execute(any(RedisScript.class), anyList(), any(), timeoutCaptor.capture());
        // 现状断言:2 按 ×1000 换算为 2000;类注释宣称单位为分钟,与实际换算不符,修正时需同步调整此处
        assertEquals(2000, ((Number) timeoutCaptor.getValue()).intValue());

        assertTrue(redisLock.unLock("order:unpaid:1"));
    }

    /**
     * 加锁失败(Key 已被其他线程持有):返回 false 且不启动看门狗。
     */
    @Test
    void lock_whenKeyHeldByOthers_returnsFalseWithoutWatchdog() throws Exception {
        lockScriptResult = 0L;

        assertFalse(redisLock.lock("order:unpaid:1"));
        assertNull(currentWatchdog(), "加锁失败时不应启动看门狗线程");
    }

    /**
     * 解锁成功:校验锁值匹配后 DEL,并关闭看门狗线程。
     */
    @Test
    void unlock_whenLockValueMatches_deletesKeyAndStopsWatchdog() throws Exception {
        assertTrue(redisLock.lock("order:unpaid:1"));
        ExecutorService watchdog = currentWatchdog();
        assertNotNull(watchdog);

        assertTrue(redisLock.unLock("order:unpaid:1"));

        ArgumentCaptor<RedisScript> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate).execute(scriptCaptor.capture(), anyList(), any());
        assertTrue(scriptCaptor.getValue().getScriptAsString().contains("del"),
                "释放锁必须先校验锁值再 DEL,防止误删他人持有的锁");
        assertTrue(watchdog.isShutdown(), "解锁成功后应关闭看门狗线程");
    }

    /**
     * 解锁失败(锁值不匹配):返回 false,不删除 Key,也不关闭看门狗。
     */
    @Test
    void unlock_whenLockValueMismatched_returnsFalseAndKeepsWatchdog() throws Exception {
        assertTrue(redisLock.lock("order:unpaid:1"));
        ExecutorService watchdog = currentWatchdog();
        unlockScriptResult = 0L;

        assertFalse(redisLock.unLock("order:unpaid:1"));
        assertFalse(watchdog.isShutdown(), "锁值不匹配时应保持看门狗运行");
    }

    /**
     * 同线程重复加锁:复用同一锁值,实现可重入语义。
     */
    @Test
    void lock_sameThreadSecondAcquire_reusesSameLockValue() throws Exception {
        assertTrue(redisLock.lock("order:unpaid:1"));
        ExecutorService firstWatchdog = currentWatchdog();
        firstWatchdog.shutdownNow(); // 释放第一次加锁的看门狗,避免被第二次加锁覆盖后泄漏

        assertTrue(redisLock.lock("order:unpaid:1"));

        ArgumentCaptor<Object> valueCaptor = ArgumentCaptor.forClass(Object.class);
        verify(redisTemplate, times(2)).execute(any(RedisScript.class), anyList(), valueCaptor.capture(), any());
        List<Object> lockValues = valueCaptor.getAllValues();
        assertEquals(2, lockValues.size());
        assertEquals(lockValues.get(0), lockValues.get(1), "同一线程重复加锁应复用同一锁值(可重入语义)");

        assertTrue(redisLock.unLock("order:unpaid:1"));
    }

    /**
     * 通过反射读取当前线程的看门狗线程池。
     *
     * @return 看门狗线程池,未启动时为 null
     */
    private ExecutorService currentWatchdog() throws Exception {
        Field field = RedisLock.class.getDeclaredField("executorServiceThreadLocal");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        ThreadLocal<ExecutorService> threadLocal = (ThreadLocal<ExecutorService>) field.get(redisLock);
        return threadLocal.get();
    }
}
