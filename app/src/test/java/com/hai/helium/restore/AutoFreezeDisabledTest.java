package com.hai.helium.restore;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.hai.helium.action.ActionResult;
import com.hai.helium.action.ActionStatus;
import com.hai.helium.FakeSharedPreferences;
import com.hai.helium.managed.FreezeMethod;
import com.hai.helium.managed.ManagedStore;
import com.hai.helium.managed.SettingsStore;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A-T07：autoFreeze=false 时不登记 pending、不启动服务、不发通道命令。
 */
public class AutoFreezeDisabledTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void disabledAutoFreezeNeverRegistersStartsServiceOrRunsCommands() throws Exception {
        ManagedStore store = new ManagedStore(new File(tmp.getRoot(), "managed_v1.json"));
        SettingsStore settings = new SettingsStore(new FakeSharedPreferences());
        assertFalse(settings.isAutoFreeze());

        PendingFreezeLedger ledger = new PendingFreezeLedger(store, settings);
        AtomicInteger ensureCount = new AtomicInteger(0);
        AtomicInteger commandCount = new AtomicInteger(0);
        AutoFreezeScheduler scheduler = new AutoFreezeScheduler(store, settings, ledger, () -> 1000L,
                new AutoFreezeScheduler.ServiceBridge() {
                    @Override
                    public void ensureRunning() {
                        ensureCount.incrementAndGet();
                    }

                    @Override
                    public void scheduleRecheck(String pkg, long delayMs, long epoch) {
                    }

                    @Override
                    public void stopService() {
                    }
                });

        assertFalse(scheduler.register("com.example.a", "LAUNCH"));
        assertEquals(AutoFreezeScheduler.AttemptOutcome.SKIPPED_DISABLED,
                scheduler.onLeave("com.example.a", "LEAVE",
                        new AutoFreezeScheduler.ForegroundProbe() {
                            @Override
                            public ForegroundKnowledge.ActivityState readActivity(String pkg) {
                                return ForegroundKnowledge.ActivityState.BACKGROUND;
                            }

                            @Override
                            public ForegroundKnowledge.ServiceState readService(String pkg) {
                                return ForegroundKnowledge.ServiceState.NONE;
                            }
                        },
                        new AutoFreezeScheduler.FreezePerformer() {
                            @Override
                            public boolean isChannelReady() {
                                return true;
                            }

                            @Override
                            public boolean isPackageMissing(String pkg) {
                                return false;
                            }

                            @Override
                            public ActionResult refreeze(String pkg, FreezeMethod method, boolean forceStopOnFreeze) {
                                commandCount.incrementAndGet();
                                return ActionResult.of(ActionStatus.OK, pkg, method, "ok");
                            }
                        }));
        scheduler.reconcileOnStartup();

        assertTrue(store.load().pending.isEmpty());
        assertEquals(0, ensureCount.get());
        assertEquals(0, commandCount.get());
    }
}
