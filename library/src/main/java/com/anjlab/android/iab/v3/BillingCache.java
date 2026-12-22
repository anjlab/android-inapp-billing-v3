/**
 * Copyright 2014 AnjLab
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.anjlab.android.iab.v3;

import android.content.Context;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

class BillingCache extends BillingBase
{
	private static final String ENTRY_DELIMITER = "#####";
	private static final String LINE_DELIMITER = ">>>>>";
	private static final String VERSION_KEY = ".version";

	private HashMap<String, PurchaseInfo> data;
	private String cacheKey;
	private String version;

	BillingCache(Context context, String key)
	{
		super(context);
		data = new HashMap<>();
		cacheKey = key;
		load();
	}

	private String getPreferencesCacheKey()
	{
		return getPreferencesBaseKey() + cacheKey;
	}

	private String getPreferencesVersionKey()
	{
		return getPreferencesCacheKey() + VERSION_KEY;
	}

	private static boolean isPendingPurchase(PurchaseInfo info)
	{
		return info != null
				&& info.purchaseData != null
				&& info.purchaseData.purchaseState == PurchaseState.Pending;
	}

	private void load()
	{
		boolean skippedPending = false;
		String[] entries = loadString(getPreferencesCacheKey(), "").split(Pattern.quote(ENTRY_DELIMITER));
		for (String entry : entries)
		{
			if (TextUtils.isEmpty(entry))
			{
				continue;
			}
			String[] parts = entry.split(Pattern.quote(LINE_DELIMITER));
			PurchaseInfo info = null;
			if (parts.length > 2)
			{
				info = new PurchaseInfo(parts[1], parts[2]);
			}
			else if (parts.length > 1)
			{
				info = new PurchaseInfo(parts[1], null);
			}
			if (info == null)
			{
				continue;
			}
			if (isPendingPurchase(info))
			{
				skippedPending = true;
			}
			else
			{
				data.put(parts[0], info);
			}
		}
		if (skippedPending)
		{
			flush();
		}
		else
		{
			version = getCurrentVersion();
		}
	}

	private void flush()
	{
		ArrayList<String> output = new ArrayList<>();
		for (String productId : data.keySet())
		{
			PurchaseInfo info = data.get(productId);
			String entry = productId + LINE_DELIMITER + info.responseData;
			if (info.signature != null)
			{
				entry += LINE_DELIMITER + info.signature;
			}
			output.add(entry);
		}
		saveString(getPreferencesCacheKey(), TextUtils.join(ENTRY_DELIMITER, output));
		version = UUID.randomUUID().toString();
		saveString(getPreferencesVersionKey(), version);
	}

	boolean includesProduct(String productId)
	{
		reloadDataIfNeeded();
		return data.containsKey(productId);
	}

	PurchaseInfo getDetails(String productId)
	{
		reloadDataIfNeeded();
		return data.containsKey(productId) ? data.get(productId) : null;
	}

	void put(String productId, String details, String signature)
	{
		reloadDataIfNeeded();
		PurchaseInfo info = new PurchaseInfo(details, signature);
		if (isPendingPurchase(info))
		{
			return;
		}
		PurchaseInfo existing = data.get(productId);
		if (existing == null
			|| !TextUtils.equals(existing.responseData, details)
			|| !TextUtils.equals(existing.signature, signature))
		{
			data.put(productId, info);
			flush();
		}
	}

	void remove(String productId)
	{
		reloadDataIfNeeded();
		if (data.containsKey(productId))
		{
			data.remove(productId);
			flush();
		}
	}

	void clear()
	{
		reloadDataIfNeeded();
		data.clear();
		flush();
	}

	private String getCurrentVersion()
	{
		return loadString(getPreferencesVersionKey(), "0");
	}

	private void reloadDataIfNeeded()
	{
		if (!version.equalsIgnoreCase(getCurrentVersion()))
		{
			data.clear();
			load();
		}
	}

	List<String> getContents()
	{
		reloadDataIfNeeded();
		return new ArrayList<>(data.keySet());
	}

	@Override
	public String toString()
	{
		return TextUtils.join(", ", data.keySet());
	}
}
