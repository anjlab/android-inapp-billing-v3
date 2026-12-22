package com.anjlab.android.iab.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.os.Looper;

import com.android.billingclient.api.BillingClient;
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

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BillingCacheTest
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

    private static String purchaseJson(String productId, String token, boolean autoRenewing)
    {
        return purchaseJson(productId, token, 0, autoRenewing);
    }

    private static String purchaseJson(String productId, String token, int purchaseState, boolean autoRenewing)
    {
        return "{"
                + "\"orderId\":\"GPA.1111-2222\","
                + "\"packageName\":\"com.example.app\","
                + "\"productId\":\"" + productId + "\","
                + "\"purchaseTime\":1700000000000,"
                + "\"purchaseState\":" + purchaseState + ","
                + "\"purchaseToken\":\"" + token + "\","
                + "\"autoRenewing\":" + autoRenewing
                + "}";
    }

    private static Purchase mockPurchase(String productId, int state)
    {
        Purchase p = mock(Purchase.class);
        when(p.getPurchaseState()).thenReturn(state);
        when(p.getOriginalJson()).thenReturn(purchaseJson(productId, "tok-" + productId, false));
        when(p.getSignature()).thenReturn("sig-" + productId);
        return p;
    }

    @Test
    public void getContentsReloadsWhenPeerCacheUpdates()
    {
        BillingCache cacheA = new BillingCache(context, ".products.cache.test");
        BillingCache cacheB = new BillingCache(context, ".products.cache.test");

        assertTrue(cacheA.getContents().isEmpty());

        cacheB.put("pro_unlock", purchaseJson("pro_unlock", "tok-1", false), "sig-1");

        // cacheA has never read since cacheB flushed — getContents() must reload.
        List<String> contents = cacheA.getContents();
        assertEquals(Collections.singletonList("pro_unlock"), contents);
    }

    @Test
    public void putUpdatesExistingProductWhenDetailsOrSignatureChange()
    {
        BillingCache cache = new BillingCache(context, ".subs.cache.test");

        cache.put("sub_monthly", purchaseJson("sub_monthly", "tok-old", true), "sig-old");
        PurchaseInfo initial = cache.getDetails("sub_monthly");
        assertNotNull(initial);
        assertTrue(initial.purchaseData.autoRenewing);
        assertEquals("tok-old", initial.purchaseData.purchaseToken);

        // Updated purchase (e.g. canceled renewal or renewed token) must overwrite stale entry.
        cache.put("sub_monthly", purchaseJson("sub_monthly", "tok-new", false), "sig-new");
        PurchaseInfo updated = cache.getDetails("sub_monthly");
        assertNotNull(updated);
        assertFalse(updated.purchaseData.autoRenewing);
        assertEquals("tok-new", updated.purchaseData.purchaseToken);
        assertEquals("sig-new", updated.signature);

        // Fresh instance reads updated entry from preferences.
        BillingCache reloaded = new BillingCache(context, ".subs.cache.test");
        assertEquals("tok-new", reloaded.getDetails("sub_monthly").purchaseData.purchaseToken);
    }

    @Test
    public void flushAndReloadPreservesNullSignature()
    {
        BillingCache writer = new BillingCache(context, ".products.cache.nullsig");
        writer.put("test_sku", purchaseJson("test_sku", "tok-1", false), null);

        BillingCache reader = new BillingCache(context, ".products.cache.nullsig");
        PurchaseInfo info = reader.getDetails("test_sku");
        assertNotNull(info);
        assertNull("null signature must not deserialize as literal \"null\"", info.signature);
    }

    @Test
    public void loadOwnedPurchasesSkipsPendingPurchasesAndCachesPurchased()
    {
        BillingClient client = mock(BillingClient.class);
        when(client.isReady()).thenReturn(true);

        Purchase owned = mockPurchase("sku_owned", Purchase.PurchaseState.PURCHASED);
        Purchase pending = mockPurchase("sku_pending", Purchase.PurchaseState.PENDING);
        Purchase unspecified = mockPurchase("sku_unknown", Purchase.PurchaseState.UNSPECIFIED_STATE);

        BillingResult ok = BillingResult.newBuilder()
                .setResponseCode(BillingClient.BillingResponseCode.OK)
                .build();

        doAnswer(invocation ->
        {
            PurchasesResponseListener listener = invocation.getArgument(1);
            listener.onQueryPurchasesResponse(ok, Arrays.asList(owned, pending, unspecified));
            return null;
        }).when(client).queryPurchasesAsync(any(QueryPurchasesParams.class), any(PurchasesResponseListener.class));

        BillingProcessor bp = new BillingProcessor(context, null, null, null, client);
        bp.loadOwnedPurchasesFromGoogleAsync(null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue("PURCHASED item must be cached", bp.isPurchased("sku_owned"));
        assertFalse("PENDING item must not be cached as owned", bp.isPurchased("sku_pending"));
        assertFalse("UNSPECIFIED_STATE item must not be cached as owned", bp.isPurchased("sku_unknown"));
        assertEquals(Collections.singletonList("sku_owned"), bp.listOwnedProducts());
    }

    @Test
    public void loadFiltersPreviouslyCachedPendingPurchasesWhilePreservingOwnedOfflineEntries()
    {
        // Simulate persisted cache written by an older version containing both a legitimate
        // PURCHASED item (purchaseState=0) and a leaked PENDING item (purchaseState=4).
        String baseKey = context.getPackageName() + "_preferences";
        String ownedEntry = "pro_unlock>>>>>" + purchaseJson("pro_unlock", "tok-owned", 0, false) + ">>>>>sig-owned";
        String pendingEntry = "pending_coins>>>>>"
                + purchaseJson("pending_coins", "tok-pending", 4, false) + ">>>>>sig-pending";
        String ownedSubEntry = "active_sub>>>>>"
                + purchaseJson("active_sub", "tok-sub-owned", 0, true) + ">>>>>sig-sub-owned";
        String pendingSubEntry = "pending_sub>>>>>"
                + purchaseJson("pending_sub", "tok-sub-pending", 4, true) + ">>>>>sig-sub-pending";

        context.getSharedPreferences(baseKey, Context.MODE_PRIVATE)
                .edit()
                .putString(baseKey + ".products.cache.v2_6", ownedEntry + "#####" + pendingEntry)
                .putString(baseKey + ".subscriptions.cache.v2_6", ownedSubEntry + "#####" + pendingSubEntry)
                .commit();

        // Offline / disconnected BillingClient: no Google Play refresh can succeed.
        BillingClient offlineClient = mock(BillingClient.class);
        when(offlineClient.isReady()).thenReturn(false);

        BillingProcessor bp = new BillingProcessor(context, null, null, null, offlineClient);

        assertTrue("legitimate offline owned product must remain entitled", bp.isPurchased("pro_unlock"));
        assertFalse("previously cached PENDING product must be filtered out on load",
                bp.isPurchased("pending_coins"));
        assertNull("filtered PENDING product must not return PurchaseInfo", bp.getPurchaseInfo("pending_coins"));
        assertEquals(Collections.singletonList("pro_unlock"), bp.listOwnedProducts());

        assertTrue("legitimate offline owned subscription must remain entitled", bp.isSubscribed("active_sub"));
        assertFalse("previously cached PENDING subscription must be filtered out on load",
                bp.isSubscribed("pending_sub"));
        assertEquals(Collections.singletonList("active_sub"), bp.listOwnedSubscriptions());

        // Persisted preferences must also be scrubbed while retaining the owned product.
        String persistedProducts = context.getSharedPreferences(baseKey, Context.MODE_PRIVATE)
                .getString(baseKey + ".products.cache.v2_6", "");
        assertTrue(persistedProducts.contains("pro_unlock"));
        assertFalse(persistedProducts.contains("pending_coins"));
    }
}
