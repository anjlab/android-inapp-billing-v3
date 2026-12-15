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
        return "{"
                + "\"orderId\":\"GPA.1111-2222\","
                + "\"packageName\":\"com.example.app\","
                + "\"productId\":\"" + productId + "\","
                + "\"purchaseTime\":1700000000000,"
                + "\"purchaseState\":0,"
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
}
