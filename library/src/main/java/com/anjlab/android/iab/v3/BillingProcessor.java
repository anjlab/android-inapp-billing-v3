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

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.AcknowledgePurchaseResponseListener;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.ConsumeParams;
import com.android.billingclient.api.ConsumeResponseListener;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.ProductDetailsResponseListener;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.PurchasesResponseListener;
import com.android.billingclient.api.PurchasesUpdatedListener;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryProductDetailsResult;
import com.android.billingclient.api.QueryPurchasesParams;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.AsyncTask;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

public class BillingProcessor extends BillingBase
{

	/**
	 * Callback methods where billing events are reported.
	 * Apps must implement one of these to construct a BillingProcessor.
	 */
	public interface IBillingHandler
	{
		void onProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details);

		void onPurchaseHistoryRestored();

		void onBillingError(int errorCode, @Nullable Throwable error);

		/**
		 * Called when a billing error occurs, including the associated {@code productId}
		 * when the error can be reliably attributed to a single product (or {@code null}
		 * for connection-level, multi-product, or ambiguous/unattributed errors).
		 *
		 * <p>The default implementation delegates to {@link #onBillingError(int, Throwable)}
		 * for full source and binary compatibility with existing implementations. Because
		 * {@link #onBillingError(int, Throwable)} remains abstract on this interface,
		 * implementations must still provide it (for example, as a no-op) alongside
		 * overriding this overload; when this overload is overridden, the two-argument
		 * method is not called unless you delegate to it yourself.
		 *
		 * @param errorCode Billing response code or {@link Constants} error code
		 * @param error Optional underlying cause
		 * @param productId Associated product ID if the error can be reliably tied to a
		 *     single product, or {@code null} otherwise
		 */
		default void onBillingError(int errorCode, @Nullable Throwable error, @Nullable String productId)
		{
			onBillingError(errorCode, error);
		}

		void onBillingInitialized();

		/**
		 * Called when Google reports a purchase in PENDING state — deferred
		 * payment methods such as cash-at-convenience-store, carrier billing,
		 * or slow credit-card auth. The purchase is <b>not</b> yet entitled;
		 * do not grant anything here. Surface a "payment pending" UI and wait
		 * for the transition to PURCHASED, which will be delivered via
		 * {@link #onProductPurchased} on the next {@code onPurchasesUpdated}
		 * event or on the next init (covered by
		 * {@code loadOwnedPurchasesFromGoogleAsync}).
		 *
		 * <p>Default no-op for source compatibility with pre-3.0
		 * implementations. Override to react to pending purchases. See
		 * <a href="https://developer.android.com/google/play/billing/integrate#pending">
		 * Handling pending transactions</a>.
		 */
		default void onPurchasePending(@NonNull String productId, @Nullable PurchaseInfo details)
		{
		}
	}

	/**
	 * Callback methods for notifying about success or failure attempt to fetch purchases from the server.
	 */
	public interface IPurchasesResponseListener
	{
		void onPurchasesSuccess();

		void onPurchasesError();
	}

	/**
	 * Callback methods where result of SkuDetails fetch returned or error message on failure.
	 *
	 * @deprecated use {@link IProductDetailsResponseListener} for the full Billing Library 9
	 *     {@link ProductDetails} shape (multi-offer subscriptions, pricing phases, base plans).
	 */
	@Deprecated
	public interface ISkuDetailsResponseListener
	{
		void onSkuDetailsResponse(@Nullable List<SkuDetails> products);

		void onSkuDetailsError(String error);
	}

	/**
	 * Callback methods delivering raw Billing Library 9 {@link ProductDetails} objects — the
	 * full product information including subscription offer trees, pricing phases, and base
	 * plans. Prefer this over the legacy {@link ISkuDetailsResponseListener}.
	 */
	public interface IProductDetailsResponseListener
	{
		void onProductDetailsResponse(@NonNull List<ProductDetails> products);

		void onProductDetailsError(@NonNull String error);
	}

	private static final Date DATE_MERCHANT_LIMIT_1; //5th December 2012
	private static final Date DATE_MERCHANT_LIMIT_2; //21st July 2015

	static
	{
		Calendar calendar = Calendar.getInstance();
		calendar.set(2012, Calendar.DECEMBER, 5);
		DATE_MERCHANT_LIMIT_1 = calendar.getTime();
		calendar.set(2015, Calendar.JULY, 21);
		DATE_MERCHANT_LIMIT_2 = calendar.getTime();
	}

	private static final String LOG_TAG = "iabv3";
	private static final String SETTINGS_VERSION = ".v2_6";
	private static final String RESTORE_KEY = ".products.restored" + SETTINGS_VERSION;
	private static final String MANAGED_PRODUCTS_CACHE_KEY = ".products.cache" + SETTINGS_VERSION;
	private static final String SUBSCRIPTIONS_CACHE_KEY = ".subscriptions.cache" + SETTINGS_VERSION;
	private static final String PURCHASE_PAYLOAD_CACHE_KEY = ".purchase.last" + SETTINGS_VERSION;

	private static final long RECONNECT_TIMER_START_MILLISECONDS = 1000L;
	private static final long RECONNECT_TIMER_MAX_TIME_MILLISECONDS = 1000L * 60L * 15L;

	private long reconnectMilliseconds = RECONNECT_TIMER_START_MILLISECONDS;
	private final AtomicBoolean reconnectPending = new AtomicBoolean(false);
	private final Object activePurchaseLock = new Object();
	private final List<ActivePurchaseFlow> activePurchaseFlows = new ArrayList<>();
	private boolean hasUnattributedPurchaseResolution = false;

	private static final class ActivePurchaseFlow
	{
		final String productId;
		final String payload;

		ActivePurchaseFlow(@Nullable String productId, @Nullable String payload)
		{
			this.productId = productId;
			this.payload = payload;
		}
	}

	private BillingClient billingService;
	private String signatureBase64;
	private BillingCache cachedProducts;
	private BillingCache cachedSubscriptions;
	private IBillingHandler eventHandler;
	private String developerMerchantId;
	private boolean isSubsUpdateSupported;
	private boolean isHistoryTaskExecuted = false;

	private Handler handler = new Handler(Looper.getMainLooper());

	private class HistoryInitializationTask extends AsyncTask<Void, Void, Boolean>
	{
		@Override
		protected Boolean doInBackground(Void... nothing)
		{
			// Always refresh on init. The cache is only appended to from the
			// purchase callback path (handlePurchase -> verifyAndCachePurchase),
			// so without reconciling against Google's canonical owned list here,
			// a refunded product stays cached as "owned" forever — see #435.
			// loadOwnedPurchasesFromGoogleAsync clears and repopulates the cache
			// on success.
			final boolean firstRestore = !isPurchaseHistoryRestored();
			loadOwnedPurchasesFromGoogleAsync(null);
			return firstRestore;
		}

		@Override
		protected void onPostExecute(Boolean restored)
		{

			isHistoryTaskExecuted = true;

			if (restored)
			{
				setPurchaseHistoryRestored();
				if (eventHandler != null)
				{
					eventHandler.onPurchaseHistoryRestored();
				}
			}
			if (eventHandler != null)
			{
				eventHandler.onBillingInitialized();
			}
		}
	}

	/**
	 * Returns a new {@link BillingProcessor}, without immediately binding to Play Services. If you use
	 * this factory, then you must call {@link #initialize()} afterwards.
	 * @param context Context object
	 * @param licenseKey Licence key from Play Console
	 * @param handler callback instance
	 * @return BillingProcessor instance
	 */
	public static BillingProcessor newBillingProcessor(Context context, String licenseKey, IBillingHandler handler)
	{
		return newBillingProcessor(context, licenseKey, null, handler);
	}

	/**
	 * Returns a new {@link BillingProcessor}, without immediately binding to Play Services. If you use
	 * this factory, then you must call {@link #initialize()} afterwards.
	 * @param context Context object
	 * @param licenseKey Licence key from Play Console
	 * @param merchantId Google merchant ID
	 * @param handler callback instance
	 * @return BillingProcessor instance
	 */
	public static BillingProcessor newBillingProcessor(Context context, String licenseKey, String merchantId,
													   IBillingHandler handler)
	{
		return new BillingProcessor(context, licenseKey, merchantId, handler, false);
	}

	public BillingProcessor(Context context, String licenseKey, IBillingHandler handler)
	{
		this(context, licenseKey, null, handler);
	}

	public BillingProcessor(Context context, String licenseKey, String merchantId,
							IBillingHandler handler)
	{
		this(context, licenseKey, merchantId, handler, true);
	}

	private BillingProcessor(Context context, String licenseKey, String merchantId, IBillingHandler handler,
							 boolean bindImmediately)
	{
		super(context.getApplicationContext());
		signatureBase64 = licenseKey;
		eventHandler = handler;
		cachedProducts = new BillingCache(getContext(), MANAGED_PRODUCTS_CACHE_KEY);
		cachedSubscriptions = new BillingCache(getContext(), SUBSCRIPTIONS_CACHE_KEY);
		developerMerchantId = merchantId;
		init(context);
		if (bindImmediately)
		{
			initialize();
		}
	}

	/**
	 * Package-private constructor for unit testing with an injected {@link BillingClient}.
	 */
	BillingProcessor(Context context, String licenseKey, String merchantId,
					 IBillingHandler handler, BillingClient billingClient)
	{
		super(context.getApplicationContext());
		signatureBase64 = licenseKey;
		eventHandler = handler;
		cachedProducts = new BillingCache(getContext(), MANAGED_PRODUCTS_CACHE_KEY);
		cachedSubscriptions = new BillingCache(getContext(), SUBSCRIPTIONS_CACHE_KEY);
		developerMerchantId = merchantId;
		billingService = billingClient;
	}

	private static Intent getBindServiceIntent()
	{
		Intent intent = new Intent("com.android.vending.billing.InAppBillingService.BIND");
		intent.setPackage("com.android.vending");
		return intent;
	}

	public static boolean isIabServiceAvailable(Context context)
	{
		final PackageManager packageManager = context.getPackageManager();
		List<ResolveInfo> list = packageManager.queryIntentServices(getBindServiceIntent(), 0);
		return list != null && list.size() > 0;
	}

	private void init(Context context)
	{
		PurchasesUpdatedListener listener = new PurchasesUpdatedListener()
		{
			@Override
			public void onPurchasesUpdated(@NonNull BillingResult billingResult,
										   @Nullable List<Purchase> purchases)
			{
				handlePurchasesUpdated(billingResult, purchases);
			}
		};

		PendingPurchasesParams pendingPurchasesParams = PendingPurchasesParams.newBuilder()
				.enableOneTimeProducts()
				.build();

		billingService = BillingClient.newBuilder(context)
				.setListener(listener)
				.enablePendingPurchases(pendingPurchasesParams)
				.enableAutoServiceReconnection()
				.build();
	}

	void handlePurchasesUpdated(@NonNull BillingResult billingResult,
								@Nullable List<Purchase> purchases)
	{
		int responseCode = billingResult.getResponseCode();

		if (responseCode == BillingClient.BillingResponseCode.OK)
		{
			onPurchasesUpdatedSuccess(purchases);
			if (purchases != null)
			{
				for (final Purchase purchase : purchases)
				{
					handlePurchase(purchase);
				}
			}
		}
		else if (responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED)
		{
			String productId = consumeActivePurchaseProductIdForError();
			if (productId != null)
			{
				handleItemAlreadyOwned(productId);
			}
			else
			{
				loadOwnedPurchasesFromGoogleAsync(null);
			}
			clearPurchasePayloadIfNoActiveFlow();

			reportBillingError(
					responseCode,
					new Throwable(billingResult.getDebugMessage()),
					productId);
		}
		else
		{
			String productId = consumeActivePurchaseProductIdForError();
			clearPurchasePayloadIfNoActiveFlow();
			reportBillingError(
					responseCode,
					new Throwable(billingResult.getDebugMessage()),
					productId);
		}
	}

	/**
	 * Establishing Connection to Google Play
	 * you should call this method if used {@link #newBillingProcessor} method or called constructor
	 * with bindImmediately = false
	 */
	public void initialize()
	{
		if (billingService == null)
		{
			return;
		}

		// enableAutoServiceReconnection() lets the Play Billing client bring the
		// connection up on its own. When it reports ready before we ever call
		// startConnection(), our BillingClientStateListener is never invoked --
		// neither the success nor the failure branch. HistoryInitializationTask
		// used to hang off that callback exclusively, so the owned-purchases
		// cache was never loaded: isPurchased() stayed false, onBillingInitialized()
		// never fired, and callers were pushed into a fresh purchase for a product
		// the user already owned (Google then answers ITEM_ALREADY_OWNED).
		// Purchasing still worked throughout, which is why this hid so well.
		// Schedule the task here too, guarded by isHistoryTaskExecuted so it can
		// never run twice.
		if (billingService.isReady())
		{
			if (!isHistoryTaskExecuted)
			{
				new HistoryInitializationTask().execute();
			}
			return;
		}

		// Not ready yet: bring the connection up ourselves. The listener below
		// schedules HistoryInitializationTask on success.
		{
			billingService.startConnection(new BillingClientStateListener()
			{
				@Override
				public void onBillingSetupFinished(@NonNull BillingResult billingResult)
				{
					if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK)
					{
						reconnectMilliseconds = RECONNECT_TIMER_START_MILLISECONDS;
						// The BillingClient is ready. You can query purchases here.
						Log.d("GooglePlayConnection; ", "IsConnected");

						//Initialize history of purchases if any exist.
						if (!isHistoryTaskExecuted)
						{
							new HistoryInitializationTask().execute();
						}
					}
					else
					{
						retryBillingClientConnection();
						reportBillingError(
								billingResult.getResponseCode(),
								new Throwable(billingResult.getDebugMessage()));
					}
				}

				@Override
				public void onBillingServiceDisconnected()
				{
					// enableAutoServiceReconnection() (set on the builder) now handles
					// reconnects automatically with exponential backoff. Posting an
					// additional manual retry here raced Google's internal reconnect
					// and produced DEVELOPER_ERROR (code 5 — "Client is already in the
					// process of connecting to billing service"), see #532.
					Log.d("ServiceDisconnected; ", "BillingServiceDisconnected, auto-reconnect will handle");
				}
			});
		}

	}

	/**
	 * Retries the billing client connection with exponential backoff
	 * Max out at the time specified by RECONNECT_TIMER_MAX_TIME_MILLISECONDS (15 minutes).
	 * Guarded by {@link #reconnectPending} so that simultaneous callers
	 * (setup-failure callback + public-method paths) can't stack pending
	 * {@code startConnection} calls and trip DEVELOPER_ERROR (#532).
	 */
	private void retryBillingClientConnection()
	{
		if (!reconnectPending.compareAndSet(false, true))
		{
			return;
		}
		handler.postDelayed(new Runnable()
		{
			@Override
			public void run()
			{
				reconnectPending.set(false);
				initialize();
			}
		}, reconnectMilliseconds);

		reconnectMilliseconds =
				Math.min(reconnectMilliseconds * 2, RECONNECT_TIMER_MAX_TIME_MILLISECONDS);
	}

	/**
	 *  Check for billingClient is initialized and connected, if true then its ready for use.
	 * @return true or false
	 * */
	public boolean isConnected()
	{
		return isInitialized() &&  billingService.isReady();
	}

	/**
	 * This method should be called when you are done with BillingProcessor.
	 * BillingClient object holds a binding to the in-app billing service and the manager to handle
	 * broadcast events, which will leak unless you dispose it correctly.
	**/
	public void release()
	{
		if (handler != null)
		{
			handler.removeCallbacksAndMessages(null);
		}
		reconnectPending.set(false);
		synchronized (activePurchaseLock)
		{
			activePurchaseFlows.clear();
			hasUnattributedPurchaseResolution = false;
		}
		if (isInitialized())
		{
			Log.d(LOG_TAG, "BillingClient can only be used once -- closing connection");
			billingService.endConnection();
		}
	}

	public boolean isInitialized()
	{
		return billingService != null;
	}

	public boolean isPurchased(String productId)
	{
		return cachedProducts.includesProduct(productId);
	}

	public boolean isSubscribed(String productId)
	{
		return cachedSubscriptions.includesProduct(productId);
	}

	public List<String> listOwnedProducts()
	{
		return cachedProducts.getContents();
	}

	public List<String> listOwnedSubscriptions()
	{
		return cachedSubscriptions.getContents();
	}

	private void loadPurchasesByTypeAsync(String type, final BillingCache cacheStorage,
										  final IPurchasesResponseListener listener)
	{
		if (!isConnected())
		{
			reportPurchasesError(listener);
			retryBillingClientConnection();
			return;
		}

		QueryPurchasesParams queryPurchasesParams = QueryPurchasesParams.newBuilder()
				.setProductType(type)
				.build();

		billingService.queryPurchasesAsync(queryPurchasesParams, new PurchasesResponseListener()
		{
			@Override
			public void onQueryPurchasesResponse(@NonNull BillingResult billingResult,
												 @NonNull List<Purchase> list)
			{
				if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK)
				{
					cacheStorage.clear();
					for (Purchase purchaseItem : list)
					{
						String jsonData = purchaseItem.getOriginalJson();
						if (!TextUtils.isEmpty(jsonData))
						{
							try
							{
								/*
								  This is a replacement for the bundling in the old version
								  here we query all users' purchases and save it locally
								  However, it is also recommended to save and verify all purchases
								  on own server
								  */
								JSONObject purchase = new JSONObject(jsonData);
								cacheStorage.put(
										purchase.getString(Constants.RESPONSE_PRODUCT_ID),
										jsonData,
										purchaseItem.getSignature());
							}
							catch (Exception e)
							{
								reportBillingError(
										Constants.BILLING_ERROR_FAILED_LOAD_PURCHASES, e);
								Log.e(LOG_TAG, "Error in loadPurchasesByType", e);
								reportPurchasesError(listener);
							}
						}
					}

					reportPurchasesSuccess(listener);
				}
				else
				{
					reportPurchasesError(listener);
				}
			}
		});
	}

	/**
	 * Attempt to fetch purchases from the server and update our cache if successful
	 *
	 * @param listener invokes method onPurchasesError if all retrievals are failure,
	 *                    onPurchasesSuccess if even one retrieval succeeded
	 */
	public void loadOwnedPurchasesFromGoogleAsync(final IPurchasesResponseListener listener)
	{
		final IPurchasesResponseListener successListener = new IPurchasesResponseListener()
		{
			@Override
			public void onPurchasesSuccess()
			{
				reportPurchasesSuccess(listener);
			}

			@Override
			public void onPurchasesError()
			{
				reportPurchasesError(listener);
			}
		};

		final IPurchasesResponseListener errorListener = new IPurchasesResponseListener()
		{
			@Override
			public void onPurchasesSuccess()
			{
				reportPurchasesError(listener);
			}

			@Override
			public void onPurchasesError()
			{
				reportPurchasesError(listener);
			}
		};

		loadPurchasesByTypeAsync(
				Constants.PRODUCT_TYPE_MANAGED,
				cachedProducts,
				new IPurchasesResponseListener()
				{
					@Override
					public void onPurchasesSuccess()
					{
						loadPurchasesByTypeAsync(
								Constants.PRODUCT_TYPE_SUBSCRIPTION,
								cachedSubscriptions,
								successListener);
					}

					@Override
					public void onPurchasesError()
					{
						loadPurchasesByTypeAsync(
								Constants.PRODUCT_TYPE_SUBSCRIPTION,
								cachedSubscriptions,
								errorListener);
					}
				});
	}

	/***
	 * Purchase a product
	 *
	 * @param activity the activity calling this method
	 * @param productId the product id to purchase
	 * @return {@code false} if the billing system is not initialized, {@code productId} is empty
	 * or if an exception occurs. Will return {@code true} otherwise.
	 */
	public boolean purchase(Activity activity, String productId)
	{
		return purchase(activity, null, productId, Constants.PRODUCT_TYPE_MANAGED, null, null);
	}

	/**
	 * Purchase a product, attaching obfuscated identifiers to the billing flow.
	 *
	 * <p>{@code obfuscatedAccountId} and {@code obfuscatedProfileId} are forwarded to
	 * {@link BillingFlowParams.Builder#setObfuscatedAccountId(String)} and
	 * {@link BillingFlowParams.Builder#setObfuscatedProfileId(String)}. They are
	 * visible to Google as a one-way hash, let you correlate a purchase to a
	 * specific account / profile in your backend without exposing PII, and are
	 * useful for deduplicating cross-device purchases or detecting account
	 * sharing. Either may be {@code null}.
	 *
	 * @see <a href="https://developer.android.com/google/play/billing/developer-payload">
	 *     Developer payload — obfuscated identifiers</a>
	 */
	public boolean purchase(Activity activity, String productId,
							@Nullable String obfuscatedAccountId,
							@Nullable String obfuscatedProfileId)
	{
		return purchase(activity, null, productId, Constants.PRODUCT_TYPE_MANAGED,
						obfuscatedAccountId, obfuscatedProfileId);
	}

	/***
	 * Subscribe for a product
	 *
	 * @param activity the activity calling this method
	 * @param productId the product id to subscribe
	 * @return {@code false} if the billing system is not initialized, {@code productId} is empty
	 * or if an exception occurs. Will return {@code true} otherwise.
	 */
	public boolean subscribe(Activity activity, String productId)
	{
		return purchase(activity, null, productId, Constants.PRODUCT_TYPE_SUBSCRIPTION, null, null);
	}

	/**
	 * Subscribe for a product, attaching obfuscated identifiers to the billing flow.
	 * See {@link #purchase(Activity, String, String, String)} for a description of the
	 * identifier semantics.
	 */
	public boolean subscribe(Activity activity, String productId,
							 @Nullable String obfuscatedAccountId,
							 @Nullable String obfuscatedProfileId)
	{
		return purchase(activity, null, productId, Constants.PRODUCT_TYPE_SUBSCRIPTION,
						obfuscatedAccountId, obfuscatedProfileId);
	}

	/**
	 * Launch the billing flow using a pre-fetched {@link ProductDetails} object. Callers that
	 * already have the product details in hand (e.g. from
	 * {@link #getPurchaseProductDetailsAsync(String, IProductDetailsResponseListener)} or
	 * {@link #getSubscriptionProductDetailsAsync(String, IProductDetailsResponseListener)})
	 * can use this overload to avoid an extra round-trip to Play. For subscriptions the
	 * library selects the best offer the user is eligible for — a free trial first, then a
	 * discounted introductory offer, then the base plan — using the same selection that
	 * populates {@link SkuDetails}, so the offer charged matches the offer displayed.
	 *
	 * @param activity the activity launching the flow
	 * @param productDetails the product to purchase
	 * @return {@code false} if the billing system is not initialized or an exception occurs,
	 *     {@code true} otherwise
	 */
	public boolean purchase(Activity activity, @NonNull ProductDetails productDetails)
	{
		return purchase(activity, productDetails, null, null, null);
	}

	/**
	 * Launch the billing flow using a pre-fetched {@link ProductDetails} object, optionally
	 * upgrading or downgrading an existing subscription. See
	 * {@link #purchase(Activity, ProductDetails)} for offer-selection details.
	 *
	 * @param activity the activity launching the flow
	 * @param productDetails the product to purchase
	 * @param oldProductId the existing subscription product id being replaced, or {@code null}
	 *     for a fresh purchase
	 * @return {@code false} if the billing system is not initialized or an exception occurs,
	 *     {@code true} otherwise
	 */
	public boolean purchase(Activity activity, @NonNull ProductDetails productDetails,
							@Nullable String oldProductId)
	{
		return purchase(activity, productDetails, oldProductId, null, null);
	}

	/**
	 * Launch the billing flow using a pre-fetched {@link ProductDetails} and attach
	 * obfuscated identifiers. See {@link #purchase(Activity, String, String, String)}
	 * for a description of the identifier semantics.
	 */
	public boolean purchase(Activity activity, @NonNull ProductDetails productDetails,
							@Nullable String oldProductId,
							@Nullable String obfuscatedAccountId,
							@Nullable String obfuscatedProfileId)
	{
		if (!isConnected())
		{
			retryBillingClientConnection();
			return false;
		}
		String productId = null;
		try
		{
			productId = productDetails.getProductId();
			startPurchaseFlow(activity, productDetails, oldProductId,
							  obfuscatedAccountId, obfuscatedProfileId);
			return true;
		}
		catch (Exception e)
		{
			Log.e(LOG_TAG, "Error in purchase(ProductDetails)", e);
			reportBillingError(Constants.BILLING_ERROR_OTHER_ERROR, e, productId);
		}
		return false;
	}

	/**
	 * @deprecated always returns true.
	 * @return true
	 */
	@Deprecated
	public boolean isOneTimePurchaseSupported()
	{
		return true;
	}

	public boolean isSubscriptionUpdateSupported()
	{
		// Avoid calling the service again if this value is true
		if (isSubsUpdateSupported)
		{
			return true;
		}

		if (!isConnected())
		{
			return false;
		}

		BillingResult result =
				billingService.isFeatureSupported(BillingClient.FeatureType.SUBSCRIPTIONS_UPDATE);
		isSubsUpdateSupported = result.getResponseCode() == BillingClient.BillingResponseCode.OK;

		return isSubsUpdateSupported;
	}

	/**
	 * Change subscription i.e. upgrade or downgrade
	 *
	 * @param activity         the activity calling this method
	 * @param oldProductId     passing null or empty string will act the same as {@link #subscribe(Activity, String)}
	 * @param productId        the new subscription id
	 * @return {@code false} if {@code oldProductId} is not {@code null} AND change subscription
	 * is not supported.
	 */
	public boolean updateSubscription(Activity activity, String oldProductId, String productId)
	{
		if (oldProductId != null && !isSubscriptionUpdateSupported())
		{
			return false;
		}
		return purchase(activity, oldProductId, productId, Constants.PRODUCT_TYPE_SUBSCRIPTION, null, null);
	}

	/**
	 * Change subscription attaching obfuscated identifiers. See
	 * {@link #purchase(Activity, String, String, String)} for identifier semantics.
	 */
	public boolean updateSubscription(Activity activity, String oldProductId, String productId,
									  @Nullable String obfuscatedAccountId,
									  @Nullable String obfuscatedProfileId)
	{
		if (oldProductId != null && !isSubscriptionUpdateSupported())
		{
			return false;
		}
		return purchase(activity, oldProductId, productId, Constants.PRODUCT_TYPE_SUBSCRIPTION,
						obfuscatedAccountId, obfuscatedProfileId);
	}

	private boolean purchase(Activity activity, String productId, String purchaseType)
	{
		return purchase(activity, null, productId, purchaseType, null, null);
	}

	private boolean purchase(final Activity activity, final String oldProductId, final String productId,
							 String purchaseType,
							 @Nullable final String obfuscatedAccountId,
							 @Nullable final String obfuscatedProfileId)
	{
		if (TextUtils.isEmpty(productId))
		{
			reportBillingError(Constants.BILLING_ERROR_PRODUCT_ID_NOT_SPECIFIED, null);
			return false;
		}

		if (!isConnected() || TextUtils.isEmpty(purchaseType))
		{
			if (!isConnected())
			{
				retryBillingClientConnection();
			}

			return false;
		}

		try
		{
			QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
					.setProductList(Collections.singletonList(
							QueryProductDetailsParams.Product.newBuilder()
									.setProductId(productId)
									.setProductType(purchaseType)
									.build()))
					.build();

			billingService.queryProductDetailsAsync(
					params,
					new ProductDetailsResponseListener()
					{
						@Override
						public void onProductDetailsResponse(
								@NonNull BillingResult billingResult,
								@NonNull QueryProductDetailsResult result)
						{
							List<ProductDetails> details = result.getProductDetailsList();
							if (details != null && !details.isEmpty())
							{
								startPurchaseFlow(activity, details.get(0), oldProductId,
												  obfuscatedAccountId, obfuscatedProfileId);
							}
							else
							{
								// Product id did not resolve against the selected product type,
								// or Google returned it in result.getUnfetchedProductList().
								Log.d("onProductDetailsResponse: ", "product id mismatch with Product type");
								reportBillingError(
										Constants.BILLING_ERROR_FAILED_TO_INITIALIZE_PURCHASE,
										null,
										productId);
							}
						}
					});

			return true;
		}
		catch (Exception e)
		{
			Log.e(LOG_TAG, "Error in purchase", e);
			reportBillingError(Constants.BILLING_ERROR_OTHER_ERROR, e, productId);
		}
		return false;
	}

	private void startPurchaseFlow(final Activity activity,
								   final ProductDetails productDetails,
								   final String oldProductId,
								   @Nullable final String obfuscatedAccountId,
								   @Nullable final String obfuscatedProfileId)
	{
		final String productId = productDetails.getProductId();

		handler.post(new Runnable()
		{
			@Override
			public void run()
			{
				BillingFlowParams.ProductDetailsParams.Builder pdpBuilder =
						BillingFlowParams.ProductDetailsParams.newBuilder()
								.setProductDetails(productDetails);

				// Subscriptions require an offer token; one-time products must not set it.
				if (BillingClient.ProductType.SUBS.equals(productDetails.getProductType()))
				{
					List<ProductDetails.SubscriptionOfferDetails> offers =
							productDetails.getSubscriptionOfferDetails();
					if (offers == null || offers.isEmpty())
					{
						reportBillingError(
								Constants.BILLING_ERROR_FAILED_TO_INITIALIZE_PURCHASE,
								null,
								productId);
						return;
					}
					// Prefer a free trial, then an introductory offer, then the base
					// plan -- the same order SkuDetails reports, so what the caller
					// was shown is what actually gets purchased. Picking the base
					// plan unconditionally charged full price even when the user was
					// eligible for a trial, which pre-3.0 granted automatically.
					pdpBuilder.setOfferToken(SkuDetails.pickBestOffer(offers).getOfferToken());
				}

				BillingFlowParams.Builder billingFlowParamsBuilder = BillingFlowParams.newBuilder()
						.setProductDetailsParamsList(
								Collections.singletonList(pdpBuilder.build()));

				if (!TextUtils.isEmpty(oldProductId))
				{
					PurchaseInfo oldProductDetails = getSubscriptionPurchaseInfo(oldProductId);

					if (oldProductDetails != null)
					{
						String oldToken = oldProductDetails.purchaseData.purchaseToken;
						// No replacement mode set -> default WITH_TIME_PRORATION, preserving
						// pre-8.x behavior.
						billingFlowParamsBuilder.setSubscriptionUpdateParams(
								BillingFlowParams.SubscriptionUpdateParams
										.newBuilder()
										.setOldPurchaseToken(oldToken)
										.build());
					}
				}

				if (!TextUtils.isEmpty(obfuscatedAccountId))
				{
					billingFlowParamsBuilder.setObfuscatedAccountId(obfuscatedAccountId);
				}
				if (!TextUtils.isEmpty(obfuscatedProfileId))
				{
					billingFlowParamsBuilder.setObfuscatedProfileId(obfuscatedProfileId);
				}

				BillingFlowParams params = billingFlowParamsBuilder.build();

				String productType = productDetails.getProductType();
				if (TextUtils.isEmpty(productType))
				{
					productType = Constants.PRODUCT_TYPE_MANAGED;
				}
				String purchasePayload = productType + ":" + productId;
				if (!BillingClient.ProductType.SUBS.equals(productType))
				{
					purchasePayload += ":" + UUID.randomUUID().toString();
				}
				savePurchasePayload(purchasePayload);
				ActivePurchaseFlow activeFlow =
						registerActivePurchaseFlow(productId, purchasePayload);

				int responseCode;
				try
				{
					BillingResult launchResult = billingService.launchBillingFlow(activity, params);
					responseCode = launchResult != null
							? launchResult.getResponseCode()
							: BillingClient.BillingResponseCode.ERROR;
				}
				catch (RuntimeException e)
				{
					onPurchaseFlowLaunchFailed(activeFlow);
					throw e;
				}

				if (responseCode != BillingClient.BillingResponseCode.OK)
				{
					onPurchaseFlowLaunchFailed(activeFlow);
				}

				if (responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED)
				{
					handleItemAlreadyOwned(productId);
				}
			}
		});
	}

	private void handleItemAlreadyOwned(final String productId)
	{
		if (!isPurchased(productId) && !isSubscribed(productId))
		{
			loadOwnedPurchasesFromGoogleAsync(new IPurchasesResponseListener()
			{
				@Override
				public void onPurchasesSuccess()
				{
					handleOwnedPurchaseTransaction(productId);
				}

				@Override
				public void onPurchasesError()
				{
					handleOwnedPurchaseTransaction(productId);
				}
			});
		}
		else
		{
			handleOwnedPurchaseTransaction(productId);
		}
	}

	private void handleOwnedPurchaseTransaction(String productId)
	{
		PurchaseInfo details = getPurchaseInfo(productId);
		if (details == null)
		{
			details = getSubscriptionPurchaseInfo(productId);
		}

		if (details == null)
		{
			// Google reported ITEM_ALREADY_OWNED but neither cache holds the record
			// — surface a billing error instead of NPE'ing in checkMerchant.
			reportBillingError(Constants.BILLING_ERROR_OTHER_ERROR, null, productId);
			return;
		}

		if (!checkMerchant(details))
		{
			Log.i(LOG_TAG, "Invalid or tampered merchant id!");
			reportBillingError(Constants.BILLING_ERROR_INVALID_MERCHANT_ID, null, productId);
		}

		if (eventHandler != null)
		{
			reportProductPurchased(productId, details);
		}
	}

	/**
	 * Checks merchant's id validity. If purchase was generated by Freedom alike program it doesn't know
	 * real merchant id, unless publisher GoogleId was hacked
	 * If merchantId was not supplied function checks nothing
	 *
	 * @param details PurchaseInfo
	 * @return boolean
	 */
	private boolean checkMerchant(PurchaseInfo details)
	{
		if (developerMerchantId == null) //omit merchant id checking
		{
			return true;
		}
		if (details == null || details.purchaseData == null
			|| details.purchaseData.purchaseTime == null)
		{
			return false; //can't verify merchant id without purchase data
		}
		if (details.purchaseData.purchaseTime.before(DATE_MERCHANT_LIMIT_1)) //newest format applied
		{
			return true;
		}
		if (details.purchaseData.purchaseTime.after(DATE_MERCHANT_LIMIT_2)) //newest format applied
		{
			return true;
		}
		if (details.purchaseData.orderId == null ||
			details.purchaseData.orderId.trim().length() == 0)
		{
			return false;
		}
		int index = details.purchaseData.orderId.indexOf('.');
		if (index <= 0)
		{
			return false; //protect on missing merchant id
		}
		//extract merchant id
		String merchantId = details.purchaseData.orderId.substring(0, index);
		return merchantId.compareTo(developerMerchantId) == 0;
	}

	@Nullable
	private PurchaseInfo getPurchaseInfo(String productId, BillingCache cache)
	{
		PurchaseInfo details = cache.getDetails(productId);
		if (details != null && !TextUtils.isEmpty(details.responseData))
		{
			return details;
		}
		return null;
	}

	public void consumePurchaseAsync(final String productId, final IPurchasesResponseListener listener)
	{
		if (!isConnected())
		{
			reportPurchasesError(listener);
			retryBillingClientConnection();
			return;
		}

		try
		{
			PurchaseInfo purchaseInfo = getPurchaseInfo(productId, cachedProducts);
			if (purchaseInfo != null
				&& purchaseInfo.purchaseData != null
				&& !TextUtils.isEmpty(purchaseInfo.purchaseData.purchaseToken))
			{
				ConsumeParams consumeParams =
						ConsumeParams.newBuilder()
									 .setPurchaseToken(purchaseInfo.purchaseData.purchaseToken)
									 .build();

				billingService.consumeAsync(consumeParams, new ConsumeResponseListener()
				{
					@Override
					public void onConsumeResponse(@NonNull BillingResult billingResult,
												  @NonNull String purchaseToken)
					{
						if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK)
						{
							cachedProducts.remove(productId);
							Log.d(LOG_TAG, "Successfully consumed " + productId + " purchase.");

							reportPurchasesSuccess(listener);
						}
						else
						{
							Log.d(LOG_TAG, "Failure consume " + productId + " purchase.");
							reportBillingError(Constants.BILLING_ERROR_CONSUME_FAILED,
											   new Exception(billingResult.getDebugMessage()),
											   productId);
							reportPurchasesError(listener);
						}
					}
				});
			}
			else
			{
				reportPurchasesError(listener);
			}
		}
		catch (Exception e)
		{
			Log.e(LOG_TAG, "Error in consumePurchase", e);
			reportBillingError(Constants.BILLING_ERROR_CONSUME_FAILED, e, productId);
			reportPurchasesError(listener);
		}
	}

	private void getSkuDetailsAsync(final String productId, String purchaseType,
									final ISkuDetailsResponseListener listener)
	{
		ArrayList<String> productIdList = new ArrayList<>();
		productIdList.add(productId);
		getSkuDetailsAsync(productIdList, purchaseType, new ISkuDetailsResponseListener()
		{
			@Override
			public void onSkuDetailsResponse(@Nullable List<SkuDetails> products)
			{
				if (products != null)
				{
					if (listener != null)
					{
						reportSkuDetailsResponseCaller(products, listener);
					}
				}
			}

			@Override
			public void onSkuDetailsError(String string)
			{
				reportSkuDetailsErrorCaller(string, listener);
			}
		});
	}

	private void getProductDetailsAsync(final List<String> productIdList, final String purchaseType,
										final IProductDetailsResponseListener listener)
	{
		if (billingService == null || !billingService.isReady())
		{
			reportProductDetailsErrorCaller(
					"Failed to call queryProductDetails. Service may not be connected", listener);
			return;
		}
		if (productIdList == null || productIdList.isEmpty())
		{
			reportProductDetailsErrorCaller("Empty products list", listener);
			return;
		}

		try
		{
			List<QueryProductDetailsParams.Product> productList = new ArrayList<>(productIdList.size());
			for (String id : productIdList)
			{
				productList.add(QueryProductDetailsParams.Product.newBuilder()
						.setProductId(id)
						.setProductType(purchaseType)
						.build());
			}
			QueryProductDetailsParams queryParams = QueryProductDetailsParams.newBuilder()
					.setProductList(productList)
					.build();

			billingService.queryProductDetailsAsync(
					queryParams,
					new ProductDetailsResponseListener()
					{
						@Override
						public void onProductDetailsResponse(
								@NonNull BillingResult billingResult,
								@NonNull QueryProductDetailsResult result)
						{
							int response = billingResult.getResponseCode();
							if (response == BillingClient.BillingResponseCode.OK)
							{
								List<ProductDetails> detailsList = result.getProductDetailsList();
								reportProductDetailsResponseCaller(
										detailsList != null ? detailsList : Collections.emptyList(),
										listener);
							}
							else
							{
								String singleProductId =
										productIdList.size() == 1 ? productIdList.get(0) : null;
								reportBillingError(response, null, singleProductId);
								String errorMessage = String.format(Locale.US,
																	"Failed to retrieve info for %d products, %d",
																	productIdList.size(), response);
								Log.e(LOG_TAG, errorMessage);

								reportProductDetailsErrorCaller(errorMessage, listener);
							}
						}
					});
		}
		catch (Exception e)
		{
			Log.e(LOG_TAG, "Failed to call queryProductDetails", e);
			String singleProductId = productIdList.size() == 1 ? productIdList.get(0) : null;
			reportBillingError(Constants.BILLING_ERROR_SKUDETAILS_FAILED, e, singleProductId);

			String msg = e.getLocalizedMessage();
			reportProductDetailsErrorCaller(msg != null ? msg : "Unknown error", listener);
		}
	}

	@SuppressWarnings("deprecation")
	private void getSkuDetailsAsync(final ArrayList<String> productIdList, String purchaseType,
									final ISkuDetailsResponseListener listener)
	{
		// Legacy path: query ProductDetails via the shared helper and translate to the
		// deprecated SkuDetails shape on the way out.
		getProductDetailsAsync(productIdList, purchaseType, new IProductDetailsResponseListener()
		{
			@Override
			public void onProductDetailsResponse(@NonNull List<ProductDetails> products)
			{
				ArrayList<SkuDetails> translated = new ArrayList<>();
				for (ProductDetails pd : products)
				{
					try
					{
						translated.add(SkuDetails.fromProductDetails(pd));
					}
					catch (JSONException jsonException)
					{
						// A partial list would silently render missing or wrong pricing.
						// Fail the whole callback instead so callers can react.
						String error = "Failed to translate ProductDetails to legacy SkuDetails for product: "
								+ pd.getProductId();
						Log.e(LOG_TAG, error, jsonException);
						reportSkuDetailsErrorCaller(error, listener);
						return;
					}
				}
				reportSkuDetailsResponseCaller(translated, listener);
			}

			@Override
			public void onProductDetailsError(@NonNull String error)
			{
				reportSkuDetailsErrorCaller(error, listener);
			}
		});
	}

	/**
	 * @deprecated use {@link #getPurchaseProductDetailsAsync(String, IProductDetailsResponseListener)}
	 *     which returns the full Billing Library 9 {@link ProductDetails}.
	 */
	@Deprecated
	public void getPurchaseListingDetailsAsync(String productId, final ISkuDetailsResponseListener listener)
	{
		 getSkuDetailsAsync(productId, Constants.PRODUCT_TYPE_MANAGED, listener);
	}

	/**
	 * @deprecated use {@link #getPurchaseProductDetailsAsync(List, IProductDetailsResponseListener)}
	 *     which returns the full Billing Library 9 {@link ProductDetails}.
	 */
	@Deprecated
	public void getPurchaseListingDetailsAsync(ArrayList<String> productIdList,
											   final ISkuDetailsResponseListener listener)
	{
		getSkuDetailsAsync(productIdList, Constants.PRODUCT_TYPE_MANAGED, listener);
	}

	/**
	 * @deprecated use {@link #getSubscriptionProductDetailsAsync(String, IProductDetailsResponseListener)}
	 *     which returns the full Billing Library 9 {@link ProductDetails}, including
	 *     multi-offer subscription trees and pricing phases.
	 */
	@Deprecated
	public void getSubscriptionListingDetailsAsync(String productId, ISkuDetailsResponseListener listener)
	{
		getSkuDetailsAsync(productId, Constants.PRODUCT_TYPE_SUBSCRIPTION, listener);
	}

	/**
	 * @deprecated use {@link #getSubscriptionProductDetailsAsync(List, IProductDetailsResponseListener)}
	 *     which returns the full Billing Library 9 {@link ProductDetails}, including
	 *     multi-offer subscription trees and pricing phases.
	 */
	@Deprecated
	public void getSubscriptionsListingDetailsAsync(ArrayList<String> productIds, ISkuDetailsResponseListener listener)
	{
		getSkuDetailsAsync(productIds, Constants.PRODUCT_TYPE_SUBSCRIPTION, listener);
	}

	/**
	 * Fetch one managed (one-time) product's {@link ProductDetails}. The listener receives
	 * Billing Library 9's native type with access to the full one-time offer details.
	 */
	public void getPurchaseProductDetailsAsync(String productId,
											   IProductDetailsResponseListener listener)
	{
		getProductDetailsAsync(Collections.singletonList(productId),
				Constants.PRODUCT_TYPE_MANAGED, listener);
	}

	/**
	 * Fetch multiple managed (one-time) products' {@link ProductDetails} in a single call.
	 */
	public void getPurchaseProductDetailsAsync(List<String> productIds,
											   IProductDetailsResponseListener listener)
	{
		getProductDetailsAsync(productIds, Constants.PRODUCT_TYPE_MANAGED, listener);
	}

	/**
	 * Fetch one subscription product's {@link ProductDetails}. The listener receives Billing
	 * Library 9's native type with the full subscription offer tree — base plan, promotional
	 * offers, and all pricing phases. Use
	 * {@link ProductDetails#getSubscriptionOfferDetails()} to enumerate the offers.
	 */
	public void getSubscriptionProductDetailsAsync(String productId,
												   IProductDetailsResponseListener listener)
	{
		getProductDetailsAsync(Collections.singletonList(productId),
				Constants.PRODUCT_TYPE_SUBSCRIPTION, listener);
	}

	/**
	 * Fetch multiple subscription products' {@link ProductDetails} in a single call.
	 */
	public void getSubscriptionProductDetailsAsync(List<String> productIds,
												   IProductDetailsResponseListener listener)
	{
		getProductDetailsAsync(productIds, Constants.PRODUCT_TYPE_SUBSCRIPTION, listener);
	}

	@Nullable
	public PurchaseInfo getPurchaseInfo(String productId)
	{
		return getPurchaseInfo(productId, cachedProducts);
	}

	@Nullable
	public PurchaseInfo getSubscriptionPurchaseInfo(String productId)
	{
		return getPurchaseInfo(productId, cachedSubscriptions);
	}

	private String detectPurchaseTypeFromPurchaseResponseData(JSONObject purchase)
	{
		String purchasePayload = getPurchasePayload();
		// regular flow, based on developer payload
		if (!TextUtils.isEmpty(purchasePayload) && purchasePayload.startsWith(Constants.PRODUCT_TYPE_SUBSCRIPTION))
		{
			return Constants.PRODUCT_TYPE_SUBSCRIPTION;
		}
		// backup check for the promo codes (no payload available)
		if (purchase != null && purchase.has(Constants.RESPONSE_AUTO_RENEWING))
		{
			return Constants.PRODUCT_TYPE_SUBSCRIPTION;
		}
		return Constants.PRODUCT_TYPE_MANAGED;
	}

	private void verifyAndCachePurchase(Purchase purchase)
	{
		String purchaseData = purchase.getOriginalJson();
		String dataSignature = purchase.getSignature();
		String productId = null;
		try
		{
			JSONObject purchaseJsonObject = new JSONObject(purchaseData);
			productId = purchaseJsonObject.getString(Constants.RESPONSE_PRODUCT_ID);
			if (verifyPurchaseSignature(productId, purchaseData, dataSignature))
			{
				String purchaseType =
						detectPurchaseTypeFromPurchaseResponseData(purchaseJsonObject);
				BillingCache cache = purchaseType.equals(Constants.PRODUCT_TYPE_SUBSCRIPTION)
						? cachedSubscriptions : cachedProducts;
				cache.put(productId, purchaseData, dataSignature);
				if (eventHandler != null)
				{
					PurchaseInfo purchaseInfo = new PurchaseInfo(purchaseData,
																 dataSignature,
																 getPurchasePayload());
					reportProductPurchased(productId, purchaseInfo);
				}
			}
			else
			{
				Log.e(LOG_TAG, "Public key signature doesn't match!");
				reportBillingError(Constants.BILLING_ERROR_INVALID_SIGNATURE, null, productId);
			}
		}
		catch (Exception e)
		{
			Log.e(LOG_TAG, "Error in verifyAndCachePurchase", e);
			reportBillingError(Constants.BILLING_ERROR_OTHER_ERROR, e, productId);
		}
		clearPurchasePayloadIfNoActiveFlow();
	}

	private boolean verifyPurchaseSignature(String productId, String purchaseData, String dataSignature)
	{
		try
		{
			/*
             * Skip the signature check if the provided License Key is NULL and return true in order to
             * continue the purchase flow
             */
			return TextUtils.isEmpty(signatureBase64) ||
				   Security.verifyPurchase(productId, signatureBase64, purchaseData, dataSignature);
		}
		catch (Exception e)
		{
			return false;
		}
	}

	public boolean isValidPurchaseInfo(PurchaseInfo purchaseInfo)
	{
		if (purchaseInfo == null || purchaseInfo.purchaseData == null)
		{
			return false;
		}
		return verifyPurchaseSignature(purchaseInfo.purchaseData.productId,
									   purchaseInfo.responseData,
									   purchaseInfo.signature) &&
			   checkMerchant(purchaseInfo);
	}

	private boolean isPurchaseHistoryRestored()
	{
		return loadBoolean(getPreferencesBaseKey() + RESTORE_KEY, false);
	}

	private void setPurchaseHistoryRestored()
	{
		saveBoolean(getPreferencesBaseKey() + RESTORE_KEY, true);
	}

	private void savePurchasePayload(String value)
	{
		saveString(getPreferencesBaseKey() + PURCHASE_PAYLOAD_CACHE_KEY, value);
	}

	private String getPurchasePayload()
	{
		return loadString(getPreferencesBaseKey() + PURCHASE_PAYLOAD_CACHE_KEY, null);
	}

	private ActivePurchaseFlow registerActivePurchaseFlow(@Nullable String productId,
														  @Nullable String payload)
	{
		ActivePurchaseFlow flow = new ActivePurchaseFlow(productId, payload);
		synchronized (activePurchaseLock)
		{
			activePurchaseFlows.add(flow);
		}
		return flow;
	}

	private void onPurchaseFlowLaunchFailed(@NonNull ActivePurchaseFlow flow)
	{
		synchronized (activePurchaseLock)
		{
			boolean removed = activePurchaseFlows.remove(flow);
			if (activePurchaseFlows.isEmpty())
			{
				hasUnattributedPurchaseResolution = false;
			}
			if (removed)
			{
				clearPurchasePayloadIfMatches(flow.payload);
			}
		}
	}

	private void onPurchasesUpdatedSuccess(@Nullable List<Purchase> purchases)
	{
		if (purchases == null || purchases.isEmpty())
		{
			return;
		}
		synchronized (activePurchaseLock)
		{
			for (Purchase purchase : purchases)
			{
				if (purchase != null)
				{
					removeMatchingActiveFlowsLocked(purchase);
				}
			}
			if (activePurchaseFlows.isEmpty())
			{
				hasUnattributedPurchaseResolution = false;
			}
		}
	}

	private void removeMatchingActiveFlowsLocked(@NonNull Purchase purchase)
	{
		List<String> products = purchase.getProducts();
		if (products != null && !products.isEmpty())
		{
			for (String productId : products)
			{
				removeFirstActiveFlowForProductLocked(productId);
			}
			return;
		}
		String productId = extractProductIdFromPurchaseJson(purchase.getOriginalJson());
		removeFirstActiveFlowForProductLocked(productId);
	}

	private void removeFirstActiveFlowForProductLocked(@Nullable String productId)
	{
		if (TextUtils.isEmpty(productId))
		{
			return;
		}
		for (int i = 0; i < activePurchaseFlows.size(); i++)
		{
			if (productId.equals(activePurchaseFlows.get(i).productId))
			{
				activePurchaseFlows.remove(i);
				return;
			}
		}
	}

	@Nullable
	private String extractProductIdFromPurchaseJson(@Nullable String originalJson)
	{
		if (TextUtils.isEmpty(originalJson))
		{
			return null;
		}
		try
		{
			JSONObject purchaseJsonObject = new JSONObject(originalJson);
			String productId = purchaseJsonObject.optString(Constants.RESPONSE_PRODUCT_ID, null);
			return !TextUtils.isEmpty(productId) ? productId : null;
		}
		catch (JSONException ignored)
		{
			return null;
		}
	}

	@Nullable
	private String consumeActivePurchaseProductIdForError()
	{
		synchronized (activePurchaseLock)
		{
			if (activePurchaseFlows.isEmpty())
			{
				hasUnattributedPurchaseResolution = false;
				return null;
			}
			String candidate = activePurchaseFlows.get(0).productId;
			boolean unambiguous = !hasUnattributedPurchaseResolution
					&& !TextUtils.isEmpty(candidate);
			if (unambiguous)
			{
				for (int i = 1; i < activePurchaseFlows.size(); i++)
				{
					if (!candidate.equals(activePurchaseFlows.get(i).productId))
					{
						unambiguous = false;
						break;
					}
				}
			}
			activePurchaseFlows.remove(0);
			if (activePurchaseFlows.isEmpty())
			{
				hasUnattributedPurchaseResolution = false;
			}
			else if (!unambiguous)
			{
				hasUnattributedPurchaseResolution = true;
			}
			return unambiguous ? candidate : null;
		}
	}

	private void clearPurchasePayloadIfMatches(@Nullable String expectedPayload)
	{
		if (!TextUtils.isEmpty(expectedPayload)
				&& expectedPayload.equals(getPurchasePayload()))
		{
			savePurchasePayload(null);
		}
	}

	private void clearPurchasePayloadIfNoActiveFlow()
	{
		synchronized (activePurchaseLock)
		{
			if (activePurchaseFlows.isEmpty() || hasUnattributedPurchaseResolution)
			{
				savePurchasePayload(null);
			}
		}
	}

	private void reportBillingError(int errorCode, @Nullable Throwable error)
	{
		reportBillingError(errorCode, error, null);
	}

	private void reportBillingError(int errorCode, @Nullable Throwable error, @Nullable String productId)
	{
		if (eventHandler != null && handler != null)
		{
			handler.post(() -> eventHandler.onBillingError(errorCode, error, productId));
		}
	}

	private void reportPurchasesSuccess(final IPurchasesResponseListener listener)
	{
		if (listener != null && handler != null)
		{
			handler.post(() -> listener.onPurchasesSuccess());
		}
	}

	private void reportPurchasesError(final IPurchasesResponseListener listener)
	{
		if (listener != null && handler != null)
		{
			handler.post(() -> listener.onPurchasesError());
		}
	}

	private void reportSkuDetailsErrorCaller(final String error, final ISkuDetailsResponseListener listener)
	{
		if (listener != null && handler != null)
		{
			handler.post(() -> listener.onSkuDetailsError(error));
		}
	}

	private void reportSkuDetailsResponseCaller(@Nullable final List<SkuDetails> products,
												final ISkuDetailsResponseListener listener)
	{
		if (listener != null && handler != null)
		{
			handler.post(() -> listener.onSkuDetailsResponse(products));
		}
	}

	private void reportProductDetailsErrorCaller(@NonNull final String error,
												 final IProductDetailsResponseListener listener)
	{
		if (listener != null && handler != null)
		{
			handler.post(() -> listener.onProductDetailsError(error));
		}
	}

	private void reportProductDetailsResponseCaller(@NonNull final List<ProductDetails> products,
													final IProductDetailsResponseListener listener)
	{
		if (listener != null && handler != null)
		{
			handler.post(() -> listener.onProductDetailsResponse(products));
		}
	}

	private void reportProductPurchased(@NonNull String productId, @Nullable PurchaseInfo details)
	{
		if (eventHandler != null && handler != null)
		{
			handler.post(() -> eventHandler.onProductPurchased(productId, details));
		}
	}

	private void handlePurchase(final Purchase purchase)
	{
		// Verify the purchase.
		// Ensure entitlement was not already granted for this purchaseToken.
		// Grant entitlement to the user.

		final int purchaseState = purchase.getPurchaseState();

		//Acknowledging purchase
		if (purchaseState == Purchase.PurchaseState.PURCHASED)
		{
			if (purchase.isAcknowledged())
			{
				verifyAndCachePurchase(purchase);
			}
			else
			{
				AcknowledgePurchaseParams acknowledgePurchaseParams =
						AcknowledgePurchaseParams.newBuilder()
												 .setPurchaseToken(purchase.getPurchaseToken())
												 .build();

				billingService.acknowledgePurchase(
						acknowledgePurchaseParams,
						new AcknowledgePurchaseResponseListener()
						{
							@Override
							public void onAcknowledgePurchaseResponse(@NonNull BillingResult billingResult)
							{
								if (billingResult.getResponseCode() == BillingClient.BillingResponseCode.OK)
								{
									verifyAndCachePurchase(purchase);
								}
								else
								{
									clearPurchasePayloadIfNoActiveFlow();
									List<String> products = purchase.getProducts();
									String productId = (products != null && products.size() == 1
											&& !TextUtils.isEmpty(products.get(0)))
											? products.get(0) : null;
									reportBillingError(
											Constants.BILLING_ERROR_FAILED_TO_ACKNOWLEDGE_PURCHASE,
											null,
											productId);
								}
							}
						});
			}
		}
		else if (purchaseState == Purchase.PurchaseState.PENDING)
		{
			// Deferred payment methods (cash at convenience store, carrier
			// billing, slow card auth). The purchase is not yet entitled —
			// surface it to the consumer so they can show "payment pending"
			// UI instead of silently dropping the event. Previously this
			// branch was missing entirely and consumers never heard about
			// the first purchase until the state transitioned to PURCHASED
			// on a later app launch (#506, #501, #450).
			reportPendingPurchase(purchase);
		}
	}

	private void reportPendingPurchase(Purchase purchase)
	{
		if (eventHandler == null)
		{
			clearPurchasePayloadIfNoActiveFlow();
			return;
		}
		String purchaseData = purchase.getOriginalJson();
		String dataSignature = purchase.getSignature();
		String productId = null;
		try
		{
			JSONObject purchaseJsonObject = new JSONObject(purchaseData);
			productId = purchaseJsonObject.getString(Constants.RESPONSE_PRODUCT_ID);
			if (!verifyPurchaseSignature(productId, purchaseData, dataSignature))
			{
				Log.e(LOG_TAG, "Public key signature doesn't match!");
				reportBillingError(Constants.BILLING_ERROR_INVALID_SIGNATURE, null, productId);
				return;
			}
			final String resolvedProductId = productId;
			final PurchaseInfo purchaseInfo = new PurchaseInfo(purchaseData,
															   dataSignature,
															   getPurchasePayload());
			// The eventHandler callback must run on the main thread for
			// parity with onProductPurchased; Billing 9's listener callbacks
			// are already main-thread, but post explicitly for consistency.
			handler.post(new Runnable()
			{
				@Override
				public void run()
				{
					if (eventHandler != null)
					{
						eventHandler.onPurchasePending(resolvedProductId, purchaseInfo);
					}
				}
			});
		}
		catch (Exception e)
		{
			Log.e(LOG_TAG, "Error in reportPendingPurchase", e);
			reportBillingError(Constants.BILLING_ERROR_OTHER_ERROR, e, productId);
		}
		finally
		{
			clearPurchasePayloadIfNoActiveFlow();
		}
	}
}
