package com.prizm.campaign.service;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.model.Campaign;
import com.prizm.campaign.model.Redemption;
import com.prizm.campaign.model.Voucher;
import com.prizm.campaign.repository.CampaignRepository;
import com.prizm.campaign.repository.RedemptionRepository;
import com.prizm.campaign.repository.VoucherRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Date;

@Service
public class VoucherService {

    private static final Logger log = LoggerFactory.getLogger(VoucherService.class);

    @Autowired
    private VoucherRepository voucherRepository;

    @Autowired
    private CampaignRepository campaignRepository;

    @Autowired
    private RedemptionRepository redemptionRepository;

    @Autowired
    private AuditClient auditClient;

    @Autowired
    private TransactionTemplate transactionTemplate;

    public RedeemResponse redeem(String code, String userId) {
        // The limit is tracked per userId, so a blank one would put every
        // anonymous caller into one shared bucket.
        if (userId == null || userId.isBlank()) {
            return RedeemResponse.fail("userId is required");
        }

        Outcome outcome = transactionTemplate.execute(tx -> redeemInTransaction(code, userId));

        // Audit only after the transaction has committed, so the row locks taken in
        // redeemInTransaction are never held across a network call.
        if (outcome.redeemed()) {
            try {
                auditClient.recordRedemption(outcome.clientCode(), outcome.response().getVoucherCode(), userId);
            } catch (Exception e) {
                log.error("audit call failed");
            }
        }

        return outcome.response();
    }

    /**
     * All checks and writes for one redemption, in a single transaction.
     *
     * Takes row locks (SELECT ... FOR UPDATE) on the voucher, then on its campaign,
     * always in that order. The campaign lock serialises redemptions within a campaign,
     * so concurrent requests can't double-redeem a voucher, oversell stock, or both
     * pass the per-user limit check. The locks live in the database, so this also
     * holds with several service instances behind a load balancer.
     */
    private Outcome redeemInTransaction(String code, String userId) {

        Voucher voucher = voucherRepository.findByCodeForUpdate(code);
        if (voucher == null) {
            return Outcome.rejected("Voucher not found");
        }

        if ("REDEEMED".equals(voucher.getStatus())) {
            return Outcome.rejected("Voucher already redeemed");
        }

        if ("VOID".equals(voucher.getStatus())) {
            return Outcome.rejected("Voucher is void");
        }

        Campaign campaign = campaignRepository.findByIdForUpdate(voucher.getCampaignId()).get();

        if (!campaign.isActive()) {
            return Outcome.rejected("Campaign is not active");
        }

        if (campaign.getRemainingStock() <= 0) {
            return Outcome.rejected("Campaign out of stock");
        }

        int limit = campaign.getMaxRedemptionsPerUser();
        if (redemptionRepository.countByCampaignIdAndUserId(campaign.getId(), userId) >= limit) {
            return Outcome.rejected("Redemption limit reached: each user may redeem at most "
                    + limit + (limit == 1 ? " voucher" : " vouchers") + " in this campaign");
        }

        voucher.setStatus("REDEEMED");
        voucher.setRedeemedBy(userId);
        voucher.setRedeemedAt(new Date());
        voucherRepository.save(voucher);

        campaign.setRemainingStock(campaign.getRemainingStock() - 1);
        campaignRepository.save(campaign);

        Redemption redemption = new Redemption(
                voucher.getId(), campaign.getId(), userId, new Date());
        redemptionRepository.save(redemption);

        return new Outcome(RedeemResponse.ok(voucher.getCode(), campaign.getRemainingStock()),
                campaign.getClientCode());
    }

    /** Result of redeemInTransaction; clientCode is only set when a voucher was redeemed. */
    private record Outcome(RedeemResponse response, String clientCode) {
        static Outcome rejected(String reason) {
            return new Outcome(RedeemResponse.fail(reason), null);
        }

        boolean redeemed() {
            return clientCode != null;
        }
    }

    public RedeemResponse voidVoucher(String code) {
        Voucher voucher = voucherRepository.findByCode(code);
        if (voucher == null) {
            return RedeemResponse.fail("Voucher not found");
        }
        voucher.setStatus("VOID");
        voucherRepository.save(voucher);
        return RedeemResponse.ok(voucher.getCode(), null);
    }
}
