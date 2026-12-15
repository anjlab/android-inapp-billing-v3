package com.anjlab.android.iab.v3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.content.SharedPreferences;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BillingBaseTest
{
    @Test
    public void saveStringUsesApplyInsteadOfCommit()
    {
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        SharedPreferences prefs = mock(SharedPreferences.class);
        Context context = mock(Context.class);
        when(context.getPackageName()).thenReturn("com.example.app");
        when(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs);
        when(prefs.edit()).thenReturn(editor);

        BillingBase base = new BillingBase(context);
        assertTrue(base.saveString("payload", "inapp:sku_1"));

        verify(editor).putString("payload", "inapp:sku_1");
        verify(editor).apply();
        verify(editor, never()).commit();
    }

    @Test
    public void saveBooleanUsesApplyInsteadOfCommit()
    {
        SharedPreferences.Editor editor = mock(SharedPreferences.Editor.class);
        SharedPreferences prefs = mock(SharedPreferences.class);
        Context context = mock(Context.class);
        when(context.getPackageName()).thenReturn("com.example.app");
        when(context.getSharedPreferences(anyString(), anyInt())).thenReturn(prefs);
        when(prefs.edit()).thenReturn(editor);

        BillingBase base = new BillingBase(context);
        assertTrue(base.saveBoolean("restored", true));

        verify(editor).putBoolean("restored", true);
        verify(editor).apply();
        verify(editor, never()).commit();
    }

    @Test
    public void saveAndLoadRoundTripImmediatelyInMemory()
    {
        BillingBase base = new BillingBase(RuntimeEnvironment.getApplication());

        assertTrue(base.saveString("test.key", "value1"));
        assertEquals("value1", base.loadString("test.key", null));

        assertTrue(base.saveString("test.key", null));
        assertNull(base.loadString("test.key", null));
        assertEquals("fallback", base.loadString("test.key", "fallback"));

        assertTrue(base.saveBoolean("test.flag", true));
        assertTrue(base.loadBoolean("test.flag", false));

        assertTrue(base.saveBoolean("test.flag", false));
        assertFalse(base.loadBoolean("test.flag", true));
    }

    @Test
    public void handlesNullSharedPreferencesGracefully()
    {
        Context context = mock(Context.class);
        when(context.getPackageName()).thenReturn("com.example.app");
        when(context.getSharedPreferences(anyString(), anyInt())).thenReturn(null);

        BillingBase base = new BillingBase(context);

        assertFalse(base.saveString("k", "v"));
        assertFalse(base.saveBoolean("b", true));
        assertEquals("def", base.loadString("k", "def"));
        assertTrue(base.loadBoolean("b", true));
    }
}
