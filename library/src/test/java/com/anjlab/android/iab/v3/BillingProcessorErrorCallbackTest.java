package com.anjlab.android.iab.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.Activity;
import android.content.Context;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.AcknowledgePurchaseResponseListener;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.ConsumeResponseListener;
import com.android.billingclient.api.ProductDetailsResponseListener;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryProductDetailsResult;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BillingProcessorErrorCallbackTest
{
    private Context context;

    private static final class ErrorEvent
    {
        final int errorCode;
        final Throwable error;
        final String productId;

        ErrorEvent(int errorCode, Throwable error, String productId)
        {
            this.errorCode = errorCode;
            this.error = error;
            this.productId = productId;
        }
    }

    @Before
    public void setUp()
    {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences(context.getPackageName() + "_preferences", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit();
    }

    private static BillingResult billingResult(int code, String message)
    {
        return BillingResult.newBuilder()
                .setResponseCode(code)
                .setDebugMessage(message)
                .build();
    }

    @Test
    public void legacyTwoArgHandlerStillReceivesErrorsExactlyOnce()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        QueryProductDetailsResult emptyResult = mock(QueryProductDetailsResult.class);
        when(emptyResult.getProductDetailsList()).thenReturn(Collections.emptyList());
        doAnswer(invocation ->
        {
            ProductDetailsResponseListener listener = invocation.getArgument(1);
            listener.onProductDetailsResponse(
                    billingResult(BillingClient.BillingResponseCode.OK, ""), emptyResult);
            return null;
        }).when(client).queryProductDetailsAsync(
                any(QueryProductDetailsParams.class), any(ProductDetailsResponseListener.class));

        AtomicInteger legacyCount = new AtomicInteger(0);
        int[] lastCode = new int[1];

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
                legacyCount.incrementAndGet();
                lastCode[0] = errorCode;
            }

            @Override
            public void onBillingInitialized()
            {
            }
        }, client);

        bp.purchase(mock(Activity.class), "missing_sku");
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, legacyCount.get());
        assertEquals(Constants.BILLING_ERROR_FAILED_TO_INITIALIZE_PURCHASE, lastCode[0]);
    }

    @Test
    public void threeArgHandlerReceivesProductIdForPurchaseAndUserCanceledErrors()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        QueryProductDetailsResult emptyResult = mock(QueryProductDetailsResult.class);
        when(emptyResult.getProductDetailsList()).thenReturn(Collections.emptyList());
        doAnswer(invocation ->
        {
            ProductDetailsResponseListener listener = invocation.getArgument(1);
            listener.onProductDetailsResponse(
                    billingResult(BillingClient.BillingResponseCode.OK, ""), emptyResult);
            return null;
        }).when(client).queryProductDetailsAsync(
                any(QueryProductDetailsParams.class), any(ProductDetailsResponseListener.class));

        List<ErrorEvent> events = new ArrayList<>();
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
                throw new AssertionError("2-arg fallback must not run when 3-arg overload is overridden");
            }

            @Override
            public void onBillingError(int errorCode, @Nullable Throwable error, @Nullable String productId)
            {
                events.add(new ErrorEvent(errorCode, error, productId));
            }

            @Override
            public void onBillingInitialized()
            {
            }
        }, client);

        bp.purchase(mock(Activity.class), "coins_100");
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.USER_CANCELED, "canceled"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(2, events.size());
        assertEquals(Constants.BILLING_ERROR_FAILED_TO_INITIALIZE_PURCHASE, events.get(0).errorCode);
        assertEquals("coins_100", events.get(0).productId);

        assertEquals(BillingClient.BillingResponseCode.USER_CANCELED, events.get(1).errorCode);
        assertEquals("coins_100", events.get(1).productId);
    }

    @Test
    public void threeArgHandlerReceivesProductIdForConsumeAndAcknowledgeFailures()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        BillingCache cache = new BillingCache(context, ".products.cache.v2_6");
        cache.put("consumable_gem",
                "{\"productId\":\"consumable_gem\",\"purchaseToken\":\"tok-gem\",\"purchaseState\":0}",
                "sig");

        doAnswer(invocation ->
        {
            ConsumeResponseListener listener = invocation.getArgument(1);
            listener.onConsumeResponse(
                    billingResult(BillingClient.BillingResponseCode.ERROR, "consume failed"),
                    "tok-gem");
            return null;
        }).when(client).consumeAsync(any(ConsumeParams.class), any(ConsumeResponseListener.class));

        doAnswer(invocation ->
        {
            AcknowledgePurchaseResponseListener listener = invocation.getArgument(1);
            listener.onAcknowledgePurchaseResponse(
                    billingResult(BillingClient.BillingResponseCode.ERROR, "ack failed"));
            return null;
        }).when(client).acknowledgePurchase(
                any(AcknowledgePurchaseParams.class), any(AcknowledgePurchaseResponseListener.class));

        List<ErrorEvent> events = new ArrayList<>();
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
            public void onBillingError(int errorCode, @Nullable Throwable error, @Nullable String productId)
            {
                events.add(new ErrorEvent(errorCode, error, productId));
            }

            @Override
            public void onBillingInitialized()
            {
            }
        }, client);

        bp.consumePurchaseAsync("consumable_gem", null);

        Purchase unacked = mock(Purchase.class);
        when(unacked.getPurchaseState()).thenReturn(Purchase.PurchaseState.PURCHASED);
        when(unacked.isAcknowledged()).thenReturn(false);
        when(unacked.getPurchaseToken()).thenReturn("tok-pro");
        when(unacked.getProducts()).thenReturn(Collections.singletonList("pro_unlock"));
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.OK, ""),
                Collections.singletonList(unacked));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(2, events.size());
        assertEquals(Constants.BILLING_ERROR_CONSUME_FAILED, events.get(0).errorCode);
        assertEquals("consumable_gem", events.get(0).productId);

        assertEquals(Constants.BILLING_ERROR_FAILED_TO_ACKNOWLEDGE_PURCHASE, events.get(1).errorCode);
        assertEquals("pro_unlock", events.get(1).productId);
    }

    @Test
    public void threeArgHandlerReceivesNullForGlobalAndMultiProductErrorsAndIdForSingleProductQuery()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(false);

        doAnswer(invocation ->
        {
            BillingClientStateListener listener = invocation.getArgument(0);
            listener.onBillingSetupFinished(
                    billingResult(BillingClient.BillingResponseCode.BILLING_UNAVAILABLE, "no play"));
            return null;
        }).when(client).startConnection(any(BillingClientStateListener.class));

        QueryProductDetailsResult emptyResult = mock(QueryProductDetailsResult.class);
        doAnswer(invocation ->
        {
            ProductDetailsResponseListener listener = invocation.getArgument(1);
            listener.onProductDetailsResponse(
                    billingResult(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "down"),
                    emptyResult);
            return null;
        }).when(client).queryProductDetailsAsync(
                any(QueryProductDetailsParams.class), any(ProductDetailsResponseListener.class));

        List<ErrorEvent> events = new ArrayList<>();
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
            public void onBillingError(int errorCode, @Nullable Throwable error, @Nullable String productId)
            {
                events.add(new ErrorEvent(errorCode, error, productId));
            }

            @Override
            public void onBillingInitialized()
            {
            }
        }, client);

        bp.initialize();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        when(client.isReady()).thenReturn(true);
        bp.getPurchaseProductDetailsAsync("single_sku", null);
        bp.getPurchaseProductDetailsAsync(Arrays.asList("sku_a", "sku_b"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(3, events.size());
        assertEquals(BillingClient.BillingResponseCode.BILLING_UNAVAILABLE, events.get(0).errorCode);
        assertNull("connection error has no productId", events.get(0).productId);

        assertEquals(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, events.get(1).errorCode);
        assertEquals("single_sku", events.get(1).productId);

        assertEquals(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, events.get(2).errorCode);
        assertNull("multi-product query error has no single productId", events.get(2).productId);
    }
}
