package com.prizm.campaign;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.service.AuditClient;
import com.prizm.campaign.service.VoucherService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Fires simultaneous redeem requests to check that the checks and writes in
 * redeem() can't be raced. Each request goes through its own DB connection,
 * the same as requests arriving on different instances behind a load balancer.
 */
@SpringBootTest
@Sql({"classpath:schema.sql", "classpath:data.sql"})
class ConcurrentRedemptionTest {

    private static final int THREADS = 10;

    @MockBean
    private AuditClient auditClient;

    @Autowired private VoucherService voucherService;
    @Autowired private CampaignRepository campaignRepository;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void sameUserRedeemingManyVouchersAtOnceGetsExactlyTheLimit() throws Exception {
        List<String> codes = addActiveVouchersToCampaign1(THREADS);

        List<Callable<RedeemResponse>> calls = new ArrayList<>();
        for (String code : codes) {
            calls.add(() -> voucherService.redeem(code, "racer"));
        }
        List<RedeemResponse> results = runConcurrently(calls);

        assertEquals(2, countOk(results));
        assertEquals(2, redemptionCount(1L, "racer"));
        assertEquals(98, remainingStock(1L));
    }

    @Test
    void manyUsersRedeemingTheSameVoucherAtOnceOnlyOneWins() throws Exception {
        List<Callable<RedeemResponse>> calls = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            String userId = "user-" + i;
            calls.add(() -> voucherService.redeem("RAYA-0001", userId));
        }
        List<RedeemResponse> results = runConcurrently(calls);

        assertEquals(1, countOk(results));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM redemption WHERE voucher_id = 1", Integer.class));
        assertEquals(99, remainingStock(1L));
    }

    @Test
    void concurrentRedemptionsCannotOversellStock() throws Exception {
        List<String> codes = addActiveVouchersToCampaign1(THREADS);
        jdbc.update("UPDATE campaign SET remaining_stock = 3 WHERE id = 1");

        List<Callable<RedeemResponse>> calls = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            String code = codes.get(i);
            String userId = "user-" + i;
            calls.add(() -> voucherService.redeem(code, userId));
        }
        List<RedeemResponse> results = runConcurrently(calls);

        assertEquals(3, countOk(results));
        assertEquals(0, remainingStock(1L));
    }

    /** Campaign 1 only has 4 active vouchers in the seed data; add more so the race is wide. */
    private List<String> addActiveVouchersToCampaign1(int count) {
        List<String> codes = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            String code = String.format("RACE-%04d", i);
            jdbc.update("INSERT INTO voucher (id, campaign_id, code, status) VALUES (?, 1, ?, 'ACTIVE')",
                    1000 + i, code);
            codes.add(code);
        }
        return codes;
    }

    /** Starts every call at the same moment and waits for all of them to finish. */
    private static List<RedeemResponse> runConcurrently(List<Callable<RedeemResponse>> calls) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(calls.size());
        CountDownLatch ready = new CountDownLatch(calls.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<RedeemResponse>> futures = new ArrayList<>();
            for (Callable<RedeemResponse> call : calls) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return call.call();
                }));
            }
            ready.await();
            start.countDown();

            List<RedeemResponse> results = new ArrayList<>();
            for (Future<RedeemResponse> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static long countOk(List<RedeemResponse> results) {
        return results.stream().filter(r -> "OK".equals(r.getResult())).count();
    }

    private int redemptionCount(long campaignId, String userId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM redemption WHERE campaign_id = ? AND user_id = ?",
                Integer.class, campaignId, userId);
    }

    private int remainingStock(long campaignId) {
        return campaignRepository.findById(campaignId).get().getRemainingStock();
    }
}
