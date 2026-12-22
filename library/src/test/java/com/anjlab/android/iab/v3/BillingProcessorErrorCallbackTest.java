package com.anjlab.android.iab.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.ConsumeResponseListener;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.ProductDetailsResponseListener;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesResponseListener;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryProductDetailsResult;
import com.android.billingclient.api.QueryPurchasesParams;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Answers;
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
    private static final String PURCHASE_PAYLOAD_SUFFIX = ".purchase.last.v2_6";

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

    private static ProductDetails mockInAppProductDetails(String productId)
    {
        ProductDetails details = mock(ProductDetails.class, invocation ->
                String.class.equals(invocation.getMethod().getReturnType())
                        ? ""
                        : Answers.RETURNS_DEFAULTS.answer(invocation));
        when(details.getProductId()).thenReturn(productId);
        when(details.getProductType()).thenReturn(BillingClient.ProductType.INAPP);
        return details;
    }

    private static BillingProcessor.IBillingHandler recordingThreeArgHandler(List<ErrorEvent> events)
    {
        return new BillingProcessor.IBillingHandler()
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
        };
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
    public void threeArgHandlerReceivesProductIdForLaunchedPurchaseAndClearsPayloadOnTerminalError()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);
        when(client.launchBillingFlow(any(Activity.class), any(BillingFlowParams.class)))
                .thenReturn(billingResult(BillingClient.BillingResponseCode.OK, ""));

        List<ErrorEvent> events = new ArrayList<>();
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

        bp.purchase(mock(Activity.class), mockInAppProductDetails("coins_100"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.USER_CANCELED, "canceled"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertNull("persisted purchase payload must be cleared after terminal error",
                bp.loadString(bp.getPreferencesBaseKey() + PURCHASE_PAYLOAD_SUFFIX, null));

        // A subsequent unsolicited error must not inherit the previous productId.
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.ERROR, "later error"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(2, events.size());
        assertEquals(BillingClient.BillingResponseCode.USER_CANCELED, events.get(0).errorCode);
        assertEquals("coins_100", events.get(0).productId);

        assertEquals(BillingClient.BillingResponseCode.ERROR, events.get(1).errorCode);
        assertNull("subsequent error after terminal error must not reuse stale productId", events.get(1).productId);
    }

    @Test
    public void preLaunchTerminalErrorsReportProductIdWithoutLeavingStalePayload()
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

        ProductDetails subWithoutOffers = mock(ProductDetails.class);
        when(subWithoutOffers.getProductId()).thenReturn("sub_no_offers");
        when(subWithoutOffers.getProductType()).thenReturn(BillingClient.ProductType.SUBS);
        when(subWithoutOffers.getSubscriptionOfferDetails()).thenReturn(Collections.emptyList());

        List<ErrorEvent> events = new ArrayList<>();
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

        bp.purchase(mock(Activity.class), "missing_sku");
        bp.purchase(mock(Activity.class), subWithoutOffers);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertNull("pre-launch failure must not leave a persisted payload",
                bp.loadString(bp.getPreferencesBaseKey() + PURCHASE_PAYLOAD_SUFFIX, null));

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.USER_CANCELED, "unsolicited"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(3, events.size());
        assertEquals(Constants.BILLING_ERROR_FAILED_TO_INITIALIZE_PURCHASE, events.get(0).errorCode);
        assertEquals("missing_sku", events.get(0).productId);

        assertEquals(Constants.BILLING_ERROR_FAILED_TO_INITIALIZE_PURCHASE, events.get(1).errorCode);
        assertEquals("sub_no_offers", events.get(1).productId);

        assertEquals(BillingClient.BillingResponseCode.USER_CANCELED, events.get(2).errorCode);
        assertNull("error after pre-launch failure must have null productId", events.get(2).productId);
    }

    @Test
    public void stalePersistedPayloadFromPreviousSessionIsNotAttributedToNewErrors()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        List<ErrorEvent> events = new ArrayList<>();
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);
        String payloadKey = bp.getPreferencesBaseKey() + PURCHASE_PAYLOAD_SUFFIX;

        // Simulate a stale payload surviving an app restart with no active flow on this instance.
        bp.saveString(payloadKey, "inapp:stale_sku:old-uuid");
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.USER_CANCELED, "canceled"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull("stale payload must be cleared on error", bp.loadString(payloadKey, null));

        // Same for ITEM_ALREADY_OWNED with a stale valid payload.
        bp.saveString(payloadKey, "inapp:stale_sku:old-uuid");
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, "already owned"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull("stale payload must be cleared on ITEM_ALREADY_OWNED", bp.loadString(payloadKey, null));

        // Preserve #560 malformed payload fallback without crashing.
        bp.saveString(payloadKey, "malformed-payload");
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, "already owned"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull("malformed payload must be cleared on ITEM_ALREADY_OWNED", bp.loadString(payloadKey, null));

        assertEquals(3, events.size());
        assertEquals(BillingClient.BillingResponseCode.USER_CANCELED, events.get(0).errorCode);
        assertNull("stale payload must not be attributed on USER_CANCELED", events.get(0).productId);

        assertEquals(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, events.get(1).errorCode);
        assertNull("stale payload must not be attributed on ITEM_ALREADY_OWNED", events.get(1).productId);

        assertEquals(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, events.get(2).errorCode);
        assertNull("malformed payload must yield null productId", events.get(2).productId);

        verify(client, times(2)).queryPurchasesAsync(
                any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));
    }

    @Test
    public void overlappingPurchaseFlowsReturnNullInsteadOfMisattributingAndRecoverOnceDrained()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);
        when(client.launchBillingFlow(any(Activity.class), any(BillingFlowParams.class)))
                .thenReturn(billingResult(BillingClient.BillingResponseCode.OK, ""));

        List<ErrorEvent> events = new ArrayList<>();
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

        // Two overlapping purchase flows for different products before either resolves.
        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_a"));
        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_b"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        // First callback could be from A or B -> must report null, never misattribute to B.
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.USER_CANCELED, "first failed"), null);
        // Second callback is still ambiguous because we don't know which flow finished first.
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.NETWORK_ERROR, "second failed"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        // Once overlapping flows have drained, a fresh single purchase is attributed again.
        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_c"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.USER_CANCELED, "third failed"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(3, events.size());
        assertEquals(BillingClient.BillingResponseCode.USER_CANCELED, events.get(0).errorCode);
        assertNull("first overlapping error must be null", events.get(0).productId);

        assertEquals(BillingClient.BillingResponseCode.NETWORK_ERROR, events.get(1).errorCode);
        assertNull("second overlapping error must still be null", events.get(1).productId);

        assertEquals(BillingClient.BillingResponseCode.USER_CANCELED, events.get(2).errorCode);
        assertEquals("product_c", events.get(2).productId);
    }

    @Test
    public void overlappingPurchaseFlowsWithItemAlreadyOwnedReturnNullAndRefreshOwnedPurchases()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);
        when(client.launchBillingFlow(any(Activity.class), any(BillingFlowParams.class)))
                .thenReturn(billingResult(BillingClient.BillingResponseCode.OK, ""));

        List<ErrorEvent> events = new ArrayList<>();
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_a"));
        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_b"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, "already owned"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, events.size());
        assertEquals(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, events.get(0).errorCode);
        assertNull("ambiguous ITEM_ALREADY_OWNED must report null productId", events.get(0).productId);
        verify(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));
        assertNull("ambiguous ITEM_ALREADY_OWNED must clear persisted payload",
                bp.loadString(bp.getPreferencesBaseKey() + PURCHASE_PAYLOAD_SUFFIX, null));
    }

    @Test
    public void overlappingPurchaseFlowsWhereOneSucceedsStillAttributesRemainingFlowError()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);
        when(client.launchBillingFlow(any(Activity.class), any(BillingFlowParams.class)))
                .thenReturn(billingResult(BillingClient.BillingResponseCode.OK, ""));

        List<ErrorEvent> events = new ArrayList<>();
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_a"));
        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_b"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        Purchase completedA = mock(Purchase.class);
        when(completedA.getPurchaseState()).thenReturn(Purchase.PurchaseState.PURCHASED);
        when(completedA.isAcknowledged()).thenReturn(true);
        when(completedA.getProducts()).thenReturn(Collections.singletonList("product_a"));
        when(completedA.getOriginalJson()).thenReturn(
                "{\"productId\":\"product_a\",\"purchaseToken\":\"tok-a\",\"purchaseState\":0}");
        when(completedA.getSignature()).thenReturn("sig-a");

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.OK, ""),
                Collections.singletonList(completedA));

        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.USER_CANCELED, "canceled b"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, events.size());
        assertEquals(BillingClient.BillingResponseCode.USER_CANCELED, events.get(0).errorCode);
        assertEquals("product_b", events.get(0).productId);
    }

    @Test
    public void launchBillingFlowFailureWithoutPurchasesUpdatedClearsActiveFlowAndPayload()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);
        when(client.launchBillingFlow(any(Activity.class), any(BillingFlowParams.class)))
                .thenReturn(billingResult(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, "disconnected"))
                .thenReturn(billingResult(BillingClient.BillingResponseCode.OK, ""));

        List<ErrorEvent> events = new ArrayList<>();
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_a"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertNull("failed launchBillingFlow must clear persisted payload",
                bp.loadString(bp.getPreferencesBaseKey() + PURCHASE_PAYLOAD_SUFFIX, null));

        // Unsolicited error after failed launch must not be attributed to product_a.
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.ERROR, "unrelated"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        // Next purchase must not be treated as overlapping with failed product_a.
        bp.purchase(mock(Activity.class), mockInAppProductDetails("product_b"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, "disconnected b"), null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(2, events.size());
        assertEquals(BillingClient.BillingResponseCode.ERROR, events.get(0).errorCode);
        assertNull(events.get(0).productId);

        assertEquals(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, events.get(1).errorCode);
        assertEquals("product_b", events.get(1).productId);
    }

    @Test
    public void threeArgHandlerReceivesProductIdForConsumeAndSingleProductAcknowledgeButNullForMultiProductAcknowledge()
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
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

        bp.consumePurchaseAsync("consumable_gem", null);

        Purchase singleProductUnacked = mock(Purchase.class);
        when(singleProductUnacked.getPurchaseState()).thenReturn(Purchase.PurchaseState.PURCHASED);
        when(singleProductUnacked.isAcknowledged()).thenReturn(false);
        when(singleProductUnacked.getPurchaseToken()).thenReturn("tok-pro");
        when(singleProductUnacked.getProducts()).thenReturn(Collections.singletonList("pro_unlock"));
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.OK, ""),
                Collections.singletonList(singleProductUnacked));

        Purchase multiProductUnacked = mock(Purchase.class);
        when(multiProductUnacked.getPurchaseState()).thenReturn(Purchase.PurchaseState.PURCHASED);
        when(multiProductUnacked.isAcknowledged()).thenReturn(false);
        when(multiProductUnacked.getPurchaseToken()).thenReturn("tok-bundle");
        when(multiProductUnacked.getProducts()).thenReturn(Arrays.asList("bundle_a", "bundle_b"));
        bp.handlePurchasesUpdated(
                billingResult(BillingClient.BillingResponseCode.OK, ""),
                Collections.singletonList(multiProductUnacked));
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(3, events.size());
        assertEquals(Constants.BILLING_ERROR_CONSUME_FAILED, events.get(0).errorCode);
        assertEquals("consumable_gem", events.get(0).productId);

        assertEquals(Constants.BILLING_ERROR_FAILED_TO_ACKNOWLEDGE_PURCHASE, events.get(1).errorCode);
        assertEquals("pro_unlock", events.get(1).productId);

        assertEquals(Constants.BILLING_ERROR_FAILED_TO_ACKNOWLEDGE_PURCHASE, events.get(2).errorCode);
        assertNull("multi-product acknowledge failure must report null productId", events.get(2).productId);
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
        BillingProcessor bp = new BillingProcessor(context, null, null, recordingThreeArgHandler(events), client);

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
