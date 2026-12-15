package com.anjlab.android.iab.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.Activity;
import android.content.Context;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.ConsumeResponseListener;
import com.android.billingclient.api.QueryPurchasesParams;
import com.android.billingclient.api.PurchasesResponseListener;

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
public class BillingProcessorBehaviorTest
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

    private static BillingResult billingResult(int code, String debugMessage)
    {
        return BillingResult.newBuilder()
                .setResponseCode(code)
                .setDebugMessage(debugMessage)
                .build();
    }

    @Test
    public void consumePurchaseAsyncReturnsImmediatelyWhenDisconnectedWithoutCallingClient()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(false);

        // Seed cache so fall-through would have invoked billingService.consumeAsync().
        BillingCache cache = new BillingCache(context, ".products.cache.v2_6");
        cache.put("coins_100",
                "{\"productId\":\"coins_100\",\"purchaseToken\":\"tok-1\",\"purchaseState\":0}",
                "sig");

        AtomicInteger errorCount = new AtomicInteger(0);
        BillingProcessor bp = new BillingProcessor(context, null, null, null, client);
        bp.consumePurchaseAsync("coins_100", new BillingProcessor.IPurchasesResponseListener()
        {
            @Override
            public void onPurchasesSuccess()
            {
                throw new AssertionError("Should not succeed when disconnected");
            }

            @Override
            public void onPurchasesError()
            {
                errorCount.incrementAndGet();
            }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("onPurchasesError must fire exactly once", 1, errorCount.get());
        verify(client, never()).consumeAsync(any(ConsumeParams.class), any(ConsumeResponseListener.class));
    }

    @Test
    public void consumePurchaseAsyncReportsErrorWhenProductNotCached()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        AtomicInteger errorCount = new AtomicInteger(0);
        BillingProcessor bp = new BillingProcessor(context, null, null, null, client);
        bp.consumePurchaseAsync("missing_sku", new BillingProcessor.IPurchasesResponseListener()
        {
            @Override
            public void onPurchasesSuccess()
            {
                throw new AssertionError("Should not succeed for uncached product");
            }

            @Override
            public void onPurchasesError()
            {
                errorCount.incrementAndGet();
            }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, errorCount.get());
        verify(client, never()).consumeAsync(any(ConsumeParams.class), any(ConsumeResponseListener.class));
    }

    @Test
    public void consumePurchaseAsyncReportsErrorWhenCachedJsonIsMalformed()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        BillingCache cache = new BillingCache(context, ".products.cache.v2_6");
        cache.put("corrupt_sku", "{not-json", "sig");

        AtomicInteger errorCount = new AtomicInteger(0);
        BillingProcessor bp = new BillingProcessor(context, null, null, null, client);
        bp.consumePurchaseAsync("corrupt_sku", new BillingProcessor.IPurchasesResponseListener()
        {
            @Override
            public void onPurchasesSuccess()
            {
                throw new AssertionError("Should not succeed for corrupt entry");
            }

            @Override
            public void onPurchasesError()
            {
                errorCount.incrementAndGet();
            }
        });
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, errorCount.get());
        verify(client, never()).consumeAsync(any(ConsumeParams.class), any(ConsumeResponseListener.class));
    }

    @Test
    public void onPurchasesUpdatedReportsNetworkAndServiceDisconnectedErrors()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        List<Integer> reportedCodes = new ArrayList<>();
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
                reportedCodes.add(errorCode);
            }

            @Override
            public void onBillingInitialized()
            {
            }
        }, client);

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.NETWORK_ERROR, "network down"),
                Collections.emptyList());
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, "disconnected"),
                Collections.emptyList());
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED, "unsupported"),
                Collections.emptyList());
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(3, reportedCodes.size());
        assertEquals(Integer.valueOf(BillingClient.BillingResponseCode.NETWORK_ERROR), reportedCodes.get(0));
        assertEquals(Integer.valueOf(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED), reportedCodes.get(1));
        assertEquals(Integer.valueOf(BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED), reportedCodes.get(2));
    }

    @Test
    public void onPurchasesUpdatedItemAlreadyOwnedHandlesMalformedPayloadWithoutCrashing()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        List<Integer> reportedCodes = new ArrayList<>();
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
                reportedCodes.add(errorCode);
            }

            @Override
            public void onBillingInitialized()
            {
            }
        }, client);

        // Write a payload without ':' delimiter to verify no ArrayIndexOutOfBoundsException occurs.
        bp.saveString(bp.getPreferencesBaseKey() + ".purchase.last.v2_6", "malformed-payload");

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, "already owned"),
                null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(Collections.singletonList(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED), reportedCodes);
        verify(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));
    }

    @Test
    public void purchaseWithEmptyProductIdReportsProductIdNotSpecified()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        List<Integer> reportedCodes = new ArrayList<>();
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
                reportedCodes.add(errorCode);
            }

            @Override
            public void onBillingInitialized()
            {
            }
        }, client);

        Activity activity = mock(Activity.class);
        assertFalse(bp.purchase(activity, ""));
        assertFalse(bp.purchase(activity, (String) null));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(2, reportedCodes.size());
        assertEquals(Integer.valueOf(Constants.BILLING_ERROR_PRODUCT_ID_NOT_SPECIFIED), reportedCodes.get(0));
        assertEquals(Integer.valueOf(Constants.BILLING_ERROR_PRODUCT_ID_NOT_SPECIFIED), reportedCodes.get(1));
    }

    @Test
    public void releaseEndsConnectionEvenWhileNotYetReadyAndCancelsPendingReconnect()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(false);

        BillingProcessor bp = new BillingProcessor(context, null, null, null, client);
        // Trigger a delayed reconnect runnable via loadOwnedPurchasesFromGoogleAsync while disconnected.
        bp.loadOwnedPurchasesFromGoogleAsync(null);

        bp.release();

        verify(client).endConnection();

        // Advance main looper past reconnect delay; startConnection must NOT be invoked after release().
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5));
        verify(client, never()).startConnection(any());
    }

    @Test
    public void isValidPurchaseInfoAndSecurityHandleNullInputsSafely()
    {
        BillingClient client = mock(BillingClient.class);
        BillingProcessor bp = new BillingProcessor(context, "dummy-key", null, null, client);

        assertFalse(bp.isValidPurchaseInfo(null));
        assertFalse(bp.isValidPurchaseInfo(new PurchaseInfo("{invalid-json", "sig")));
        assertFalse(Security.verifyPurchase(null, "dummy-key", "", ""));
        assertTrue(Security.verifyPurchase("android.test.purchased", "dummy-key", "", ""));
    }
}
