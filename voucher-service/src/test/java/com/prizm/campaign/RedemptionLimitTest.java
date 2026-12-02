package com.prizm.campaign;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.repository.VoucherRepository;
import com.prizm.campaign.service.AuditClient;
import com.prizm.campaign.service.CampaignStatsService;
import com.prizm.campaign.service.VoucherService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Per-user redemption limit.
 *
 * Seed data (data.sql): campaign 1 has active vouchers RAYA-0001/0002/0003/0006,
 * campaign 2 has MRDK-0001/0002, and user-99 already has two redemptions on
 * campaign 1 (RAYA-0004 redeemed, RAYA-0005 redeemed and later voided).
 */
@SpringBootTest
@Sql({"classpath:schema.sql", "classpath:data.sql"})
class RedemptionLimitTest {

    private static final String LIMIT_OF_2_REACHED =
            "Redemption limit reached: each user may redeem at most 2 vouchers in this campaign";

    @MockBean
    private AuditClient auditClient;

    @Autowired private VoucherService voucherService;
    @Autowired private CampaignStatsService campaignStatsService;
    @Autowired private VoucherRepository voucherRepository;
    @Autowired private CampaignRepository campaignRepository;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void existingCampaignsDefaultToALimitOfTwo() {
        List<Integer> limits = jdbc.queryForList(
                "SELECT max_redemptions_per_user FROM campaign ORDER BY id", Integer.class);

        assertEquals(List.of(2, 2, 2), limits);
    }

    @Test
    void userIsRejectedWithAReasonOnceTheyReachTheLimit() {
        assertOk(voucherService.redeem("RAYA-0001", "user-1"));
        assertOk(voucherService.redeem("RAYA-0002", "user-1"));

        RedeemResponse third = voucherService.redeem("RAYA-0003", "user-1");

        assertEquals("FAILED", third.getResult());
        assertEquals(LIMIT_OF_2_REACHED, third.getMessage());
    }

    @Test
    void rejectedRedemptionLeavesVoucherStockAndHistoryUntouched() {
        voucherService.redeem("RAYA-0001", "user-1");
        voucherService.redeem("RAYA-0002", "user-1");
        voucherService.redeem("RAYA-0003", "user-1");

        assertEquals("ACTIVE", voucherRepository.findByCode("RAYA-0003").getStatus());
        assertEquals(98, campaignRepository.findById(1L).get().getRemainingStock());
        assertEquals(2, redemptionCount(1L, "user-1"));
        verify(auditClient, times(2)).recordRedemption(any(), any(), eq("user-1"));
    }

    @Test
    void limitIsPerUser() {
        voucherService.redeem("RAYA-0001", "user-1");
        voucherService.redeem("RAYA-0002", "user-1");

        assertOk(voucherService.redeem("RAYA-0003", "user-2"));
    }

    @Test
    void limitIsPerCampaign() {
        voucherService.redeem("RAYA-0001", "user-1");
        voucherService.redeem("RAYA-0002", "user-1");

        assertOk(voucherService.redeem("MRDK-0001", "user-1"));
    }

    @Test
    void existingRedemptionHistoryCountsIncludingVoidedVouchers() {
        // user-99 redeemed RAYA-0004 and RAYA-0005 before the limit existed;
        // RAYA-0005 was voided afterwards, which does not hand the redemption back.
        RedeemResponse res = voucherService.redeem("RAYA-0001", "user-99");

        assertEquals("FAILED", res.getResult());
        assertEquals(LIMIT_OF_2_REACHED, res.getMessage());
    }

    @Test
    void voidingARedeemedVoucherDoesNotFreeUpTheLimit() {
        assertOk(voucherService.redeem("RAYA-0001", "user-1"));
        voucherService.voidVoucher("RAYA-0001");
        assertOk(voucherService.redeem("RAYA-0002", "user-1"));

        RedeemResponse third = voucherService.redeem("RAYA-0003", "user-1");

        assertEquals(LIMIT_OF_2_REACHED, third.getMessage());
    }

    @Test
    void campaignCanSetALowerLimit() {
        setLimit(1L, 1);

        assertOk(voucherService.redeem("RAYA-0001", "user-1"));
        RedeemResponse second = voucherService.redeem("RAYA-0002", "user-1");

        assertEquals("FAILED", second.getResult());
        assertEquals("Redemption limit reached: each user may redeem at most 1 voucher in this campaign",
                second.getMessage());
    }

    @Test
    void campaignCanSetAHigherLimit() {
        setLimit(1L, 3);

        assertOk(voucherService.redeem("RAYA-0001", "user-1"));
        assertOk(voucherService.redeem("RAYA-0002", "user-1"));
        assertOk(voucherService.redeem("RAYA-0003", "user-1"));
        RedeemResponse fourth = voucherService.redeem("RAYA-0006", "user-1");

        assertEquals("Redemption limit reached: each user may redeem at most 3 vouchers in this campaign",
                fourth.getMessage());
    }

    @Test
    void blankUserIdIsRejectedRatherThanSharingOneLimit() {
        RedeemResponse res = voucherService.redeem("RAYA-0001", "  ");

        assertEquals("FAILED", res.getResult());
        assertEquals("userId is required", res.getMessage());
        assertEquals("ACTIVE", voucherRepository.findByCode("RAYA-0001").getStatus());
    }

    @Test
    void campaignStatsShowTheLimit() {
        setLimit(2L, 5);

        assertEquals(2, campaignStatsService.getStats(1L).getMaxRedemptionsPerUser());
        assertEquals(5, campaignStatsService.getStats(2L).getMaxRedemptionsPerUser());
    }

    private void setLimit(long campaignId, int limit) {
        jdbc.update("UPDATE campaign SET max_redemptions_per_user = ? WHERE id = ?", limit, campaignId);
    }

    private int redemptionCount(long campaignId, String userId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM redemption WHERE campaign_id = ? AND user_id = ?",
                Integer.class, campaignId, userId);
    }

    private static void assertOk(RedeemResponse res) {
        assertEquals("OK", res.getResult(), () -> "expected OK but got: " + res.getMessage());
    }
}
