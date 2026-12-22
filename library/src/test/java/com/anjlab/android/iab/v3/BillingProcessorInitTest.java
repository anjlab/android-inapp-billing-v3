package com.anjlab.android.iab.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesResponseListener;
import com.android.billingclient.api.QueryPurchasesParams;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BillingProcessorInitTest
{
    private Context context;

    @Before
    public void setUp()
    {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences(context.getPackageName() + "_preferences", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit();
    }

    private static BillingResult billingResult(int code)
    {
        return BillingResult.newBuilder().setResponseCode(code).build();
    }

    private static Purchase mockPurchase(String productId)
    {
        Purchase purchase = mock(Purchase.class);
        String json = "{"
                + "\"orderId\":\"GPA.1234-5678\","
                + "\"packageName\":\"com.example.app\","
                + "\"productId\":\"" + productId + "\","
                + "\"purchaseTime\":1700000000000,"
                + "\"purchaseState\":0,"
                + "\"purchaseToken\":\"tok-" + productId + "\""
                + "}";
        when(purchase.getOriginalJson()).thenReturn(json);
        when(purchase.getSignature()).thenReturn("sig-" + productId);
        when(purchase.getPurchaseState()).thenReturn(Purchase.PurchaseState.PURCHASED);
        return purchase;
    }

    @Test
    public void callbacksWaitUntilOwnedPurchasesFinishLoading()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        List<PurchasesResponseListener> pendingListeners = new ArrayList<>();
        doAnswer(invocation ->
        {
            pendingListeners.add(invocation.getArgument(1));
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        List<String> events = new ArrayList<>();
        List<String> ownedAtRestore = new ArrayList<>();
        List<String> subsAtInit = new ArrayList<>();

        BillingProcessor[] holder = new BillingProcessor[1];
        BillingProcessor.IBillingHandler handler = new BillingProcessor.IBillingHandler()
        {
            @Override
            public void onProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details)
            {
            }

            @Override
            public void onPurchaseHistoryRestored()
            {
                events.add("restored");
                ownedAtRestore.addAll(holder[0].listOwnedProducts());
            }

            @Override
            public void onBillingError(int errorCode, @Nullable Throwable error)
            {
            }

            @Override
            public void onBillingInitialized()
            {
                events.add("initialized");
                subsAtInit.addAll(holder[0].listOwnedSubscriptions());
            }
        };

        BillingProcessor bp = new BillingProcessor(context, null, null, handler, client);
        holder[0] = bp;

        bp.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        // Neither callback may fire while Play's async queries are still in flight (#550).
        assertTrue("callbacks must wait for async purchase load", events.isEmpty());
        assertEquals(1, pendingListeners.size());

        // Complete INAPP query.
        pendingListeners.get(0).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.OK),
                Collections.singletonList(mockPurchase("pro_unlock")));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        // Still waiting for SUBS query before firing callbacks.
        assertTrue("callbacks must wait for both INAPP and SUBS loads", events.isEmpty());
        assertEquals(2, pendingListeners.size());

        // Complete SUBS query.
        pendingListeners.get(1).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.OK),
                Collections.singletonList(mockPurchase("monthly_sub")));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(2, events.size());
        assertEquals("restored", events.get(0));
        assertEquals("initialized", events.get(1));
        assertEquals(Collections.singletonList("pro_unlock"), ownedAtRestore);
        assertEquals(Collections.singletonList("monthly_sub"), subsAtInit);
        assertTrue(bp.isPurchased("pro_unlock"));
        assertTrue(bp.isSubscribed("monthly_sub"));
    }

    @Test
    public void secondInitRefreshesCacheBeforeOnBillingInitializedAndSkipsOneShotRestore()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        // First init populates pro_unlock and marks history restored.
        List<Purchase> firstInapp = Collections.singletonList(mockPurchase("pro_unlock"));
        AtomicInteger callCount = new AtomicInteger(0);
        doAnswer(invocation ->
        {
            PurchasesResponseListener listener = invocation.getArgument(1);
            int idx = callCount.getAndIncrement();
            List<Purchase> response = (idx == 0) ? firstInapp : Collections.emptyList();
            listener.onQueryPurchasesResponse(
                    billingResult(BillingClient.BillingResponseCode.OK), response);
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        AtomicInteger restoreCount = new AtomicInteger(0);
        AtomicInteger initCount = new AtomicInteger(0);
        boolean[] purchasedAtSecondInit = new boolean[]{true};

        BillingProcessor[] holder = new BillingProcessor[1];
        BillingProcessor.IBillingHandler handler = new BillingProcessor.IBillingHandler()
        {
            @Override
            public void onProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details)
            {
            }

            @Override
            public void onPurchaseHistoryRestored()
            {
                restoreCount.incrementAndGet();
            }

            @Override
            public void onBillingError(int errorCode, @Nullable Throwable error)
            {
            }

            @Override
            public void onBillingInitialized()
            {
                if (initCount.incrementAndGet() == 2)
                {
                    purchasedAtSecondInit[0] = holder[0].isPurchased("pro_unlock");
                }
            }
        };

        BillingProcessor first = new BillingProcessor(context, null, null, handler, client);
        holder[0] = first;
        first.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(first.isPurchased("pro_unlock"));
        assertEquals(1, restoreCount.get());

        // Second init sees empty owned list (refunded) before onBillingInitialized fires.
        BillingProcessor second = new BillingProcessor(context, null, null, handler, client);
        holder[0] = second;
        second.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(2, initCount.get());
        assertEquals("onPurchaseHistoryRestored must stay one-shot", 1, restoreCount.get());
        assertFalse("refunded product must already be evicted in onBillingInitialized", purchasedAtSecondInit[0]);
    }

    @Test
    public void initStillFiresOnBillingInitializedWhenQueryFailsWithoutMarkingRestored()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        doAnswer(invocation ->
        {
            PurchasesResponseListener listener = invocation.getArgument(1);
            listener.onQueryPurchasesResponse(
                    billingResult(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE),
                    Collections.emptyList());
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        AtomicInteger restoreCount = new AtomicInteger(0);
        AtomicInteger initCount = new AtomicInteger(0);

        BillingProcessor bp = new BillingProcessor(context, null, null, new BillingProcessor.IBillingHandler()
        {
            @Override
            public void onProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details)
            {
            }

            @Override
            public void onPurchaseHistoryRestored()
            {
                restoreCount.incrementAndGet();
            }

            @Override
            public void onBillingError(int errorCode, @Nullable Throwable error)
            {
            }

            @Override
            public void onBillingInitialized()
            {
                initCount.incrementAndGet();
            }
        }, client);

        bp.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(0, restoreCount.get());
        assertEquals(1, initCount.get());

        // Next session with working Play must still fire onPurchaseHistoryRestored.
        doAnswer(invocation ->
        {
            PurchasesResponseListener listener = invocation.getArgument(1);
            listener.onQueryPurchasesResponse(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    Collections.emptyList());
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        BillingProcessor retry = new BillingProcessor(context, null, null, new BillingProcessor.IBillingHandler()
        {
            @Override
            public void onProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details)
            {
            }

            @Override
            public void onPurchaseHistoryRestored()
            {
                restoreCount.incrementAndGet();
            }

            @Override
            public void onBillingError(int errorCode, @Nullable Throwable error)
            {
            }

            @Override
            public void onBillingInitialized()
            {
                initCount.incrementAndGet();
            }
        }, client);

        retry.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, restoreCount.get());
        assertEquals(2, initCount.get());
    }

    @Test
    public void sameInstanceRetriesFailedHistoryLoadWithoutDuplicateInitCallback()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        List<PurchasesResponseListener> pendingListeners = new ArrayList<>();
        doAnswer(invocation ->
        {
            pendingListeners.add(invocation.getArgument(1));
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        AtomicInteger restoreCount = new AtomicInteger(0);
        AtomicInteger initCount = new AtomicInteger(0);
        List<String> ownedAtRestore = new ArrayList<>();

        BillingProcessor[] holder = new BillingProcessor[1];
        BillingProcessor bp = new BillingProcessor(context, null, null, new BillingProcessor.IBillingHandler()
        {
            @Override
            public void onProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details)
            {
            }

            @Override
            public void onPurchaseHistoryRestored()
            {
                restoreCount.incrementAndGet();
                ownedAtRestore.addAll(holder[0].listOwnedProducts());
            }

            @Override
            public void onBillingError(int errorCode, @Nullable Throwable error)
            {
            }

            @Override
            public void onBillingInitialized()
            {
                initCount.incrementAndGet();
            }
        }, client);
        holder[0] = bp;

        // First attempt fails on INAPP and SUBS.
        bp.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, pendingListeners.size());
        pendingListeners.get(0).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE),
                Collections.emptyList());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(2, pendingListeners.size());
        pendingListeners.get(1).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE),
                Collections.emptyList());
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(0, restoreCount.get());
        assertEquals(1, initCount.get());
        assertFalse(bp.isPurchased("pro_unlock"));

        // Retrying initialize() on the SAME instance must re-run history load.
        bp.initialize();
        // Concurrent initialize() while retry is in flight must not start a duplicate load.
        bp.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(3, pendingListeners.size());

        pendingListeners.get(2).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.OK),
                Collections.singletonList(mockPurchase("pro_unlock")));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(4, pendingListeners.size());

        pendingListeners.get(3).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.OK),
                Collections.emptyList());
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, restoreCount.get());
        assertEquals("onBillingInitialized must not fire a second time on retry", 1, initCount.get());
        assertEquals(Collections.singletonList("pro_unlock"), ownedAtRestore);
        assertTrue(bp.isPurchased("pro_unlock"));

        // Further initialize() calls after success must be no-ops.
        bp.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        verify(client, times(4)).queryPurchasesAsync(
                any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));
    }

    @Test
    public void duplicateInitializeCallsOnlyTriggerHistoryLoadOnce()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(false);

        List<BillingClientStateListener> stateListeners = new ArrayList<>();
        doAnswer(invocation ->
        {
            stateListeners.add(invocation.getArgument(0));
            return null;
        }).when(client).startConnection(any(BillingClientStateListener.class));

        List<PurchasesResponseListener> queryListeners = new ArrayList<>();
        doAnswer(invocation ->
        {
            queryListeners.add(invocation.getArgument(1));
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        AtomicInteger initCount = new AtomicInteger(0);
        BillingProcessor bp = new BillingProcessor(context, null, null, new BillingProcessor.IBillingHandler()
        {
            @Override
            public void onProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details)
            {
            }

            @Override
            public void onPurchaseHistoryRestored()
            {
            }

            @Override
            public void onBillingError(int errorCode, @Nullable Throwable error)
            {
            }

            @Override
            public void onBillingInitialized()
            {
                initCount.incrementAndGet();
            }
        }, client);

        bp.initialize();
        when(client.isReady()).thenReturn(true);
        // Simulate caller invoking initialize() again while first query is still in flight.
        bp.initialize();
        stateListeners.get(0).onBillingSetupFinished(billingResult(BillingClient.BillingResponseCode.OK));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        // Only a single INAPP query should have been kicked off.
        assertEquals(1, queryListeners.size());

        queryListeners.get(0).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.OK), Collections.emptyList());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        queryListeners.get(1).onQueryPurchasesResponse(
                billingResult(BillingClient.BillingResponseCode.OK), Collections.emptyList());
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, initCount.get());
        verify(client, times(2)).queryPurchasesAsync(
                any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));
    }

    @Test
    public void parseErrorInLoadPurchasesReportsErrorOnceWithoutAlsoReportingSuccess()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        Purchase malformed = mock(Purchase.class);
        when(malformed.getPurchaseState()).thenReturn(Purchase.PurchaseState.PURCHASED);
        when(malformed.getOriginalJson()).thenReturn("{not-valid-json");
        when(malformed.getSignature()).thenReturn("sig");

        doAnswer(invocation ->
        {
            PurchasesResponseListener listener = invocation.getArgument(1);
            listener.onQueryPurchasesResponse(
                    billingResult(BillingClient.BillingResponseCode.OK),
                    Collections.singletonList(malformed));
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger errorCount = new AtomicInteger(0);

        BillingProcessor bp = new BillingProcessor(context, null, null, null, client);
        bp.loadOwnedPurchasesFromGoogleAsync(new BillingProcessor.IPurchasesResponseListener()
        {
            @Override
            public void onPurchasesSuccess()
            {
                successCount.incrementAndGet();
            }

            @Override
            public void onPurchasesError()
            {
                errorCount.incrementAndGet();
            }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(0, successCount.get());
        assertEquals(1, errorCount.get());
        // Exactly one INAPP query and one SUBS query (not double-triggered by double callback).
        verify(client, times(2)).queryPurchasesAsync(
                any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));
    }
}
