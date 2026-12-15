package com.anjlab.android.iab.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class PurchaseInfoEqualsTest
{
    private static final String VALID_JSON = "{"
            + "\"orderId\":\"GPA.1234-5678\","
            + "\"packageName\":\"com.example.app\","
            + "\"productId\":\"sku_1\","
            + "\"purchaseTime\":1700000000000,"
            + "\"purchaseState\":0,"
            + "\"purchaseToken\":\"tok-1\""
            + "}";

    private static final String ZERO_TIME_JSON = "{"
            + "\"orderId\":\"GPA.1234-5678\","
            + "\"packageName\":\"com.example.app\","
            + "\"productId\":\"sku_1\","
            + "\"purchaseTime\":0,"
            + "\"purchaseState\":0,"
            + "\"purchaseToken\":\"tok-1\""
            + "}";

    @Test
    public void equalsAndHashCodeHandleNullSignatureAndPayload()
    {
        PurchaseInfo a = new PurchaseInfo(VALID_JSON, null, null);
        PurchaseInfo b = new PurchaseInfo(VALID_JSON, null, null);
        PurchaseInfo c = new PurchaseInfo(VALID_JSON, "sig", null);

        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
    }

    @Test
    public void equalsAndHashCodeHandleNullPurchaseTimeAndMalformedJson()
    {
        PurchaseInfo zeroA = new PurchaseInfo(ZERO_TIME_JSON, "sig");
        PurchaseInfo zeroB = new PurchaseInfo(ZERO_TIME_JSON, "sig");
        assertNull(zeroA.purchaseData.purchaseTime);
        assertEquals(zeroA, zeroB);
        assertEquals(zeroA.hashCode(), zeroB.hashCode());

        PurchaseInfo badA = new PurchaseInfo("{invalid", "sig");
        PurchaseInfo badB = new PurchaseInfo("{invalid", "sig");
        assertNull(badA.purchaseData);
        assertEquals(badA, badB);
        assertEquals(badA.hashCode(), badB.hashCode());
        assertNotEquals(badA, zeroA);
    }
}
