package org.example.coordinator.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import org.example.coordinator.db.BillableTask;
import org.example.coordinator.db.BillingRepository;
import org.junit.jupiter.api.Test;

class BillingServiceTest {

    private final BillingRepository ledger = mock(BillingRepository.class);
    private final BillingService billing = new BillingService(ledger, 1, 1);

    @Test
    void pricesCpuAndMemorySecondsRoundedUpAndAtLeastOne() {
        assertEquals(1, BillingService.amountFor(100, 64, 1, 1, 1));    // 0.16 -> 1
        assertEquals(2, BillingService.amountFor(400, 128, 2.5, 1, 1)); // 1.0 + 0.3125 -> 2
        assertEquals(12, BillingService.amountFor(1000, 1024, 6, 1, 1)); // 6 + 6
        assertEquals(1, BillingService.amountFor(0, 0, 0, 1, 1));       // minimum
    }

    @Test
    void billsTheDepartmentTransferForAFinishedAttempt() {
        BillableTask task = new BillableTask(7, 1, 3, 400, 128, 2.5);
        when(ledger.findBillable(7)).thenReturn(Optional.of(task));

        billing.bill(7);

        verify(ledger).record(task, 2);
    }

    @Test
    void billsNothingWhenThereIsNoFinishedAttempt() {
        when(ledger.findBillable(8)).thenReturn(Optional.empty());

        billing.bill(8);

        verify(ledger, never()).record(any(), anyInt());
    }
}
