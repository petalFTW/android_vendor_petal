# Wallet passes via microG: RE notes (GMS 26.44.32, 264432035)

Source: jadx of classes3/4/11/14/15 in ~/gms-re (not in tree). Schemas decoded with ../tools/protolite_schema.py.

## Fetch
- POST https://pay-users-pa.googleapis.com/g/valuables/syncvaluables?forcehl=1&hl=<langtag>
  (enum fbvl SYNC_VALUABLES, host idx 2 -> eybr.b(PROD,1); idx 1 = https://androidpay-users-pa.googleapis.com/cm)
- Headers: Content-Type application/x-protobuf; Authorization Bearer <oauth2:https://www.googleapis.com/auth/sierra https://www.googleapis.com/auth/tapandpay>;
  User-Agent "androidpay 26.44.32 (260400-1015688330)-v264432035 (Android <PRODUCT> <ID> <MODEL> <TAGS>)". 401 -> invalidate token, retry once.
- Body iysp{1 iyso ctx, 2 Any(value=jagd bytes)}. ctx iyso{1 int64 elapsed/ts, 2 iysl{1 "com.google.android.gms",2 "264432035",3 versionName,4 enum 2}, 6 enum=1, 12 enum, 9 iysn{1 "com.google.android.gms.pay",2 ver} + iysn{tapandpay}, 13 iysk{1 MANUFACTURER,2 MODEL,3 SDK_INT,4 RELEASE,5 Build.ID}}
- jagd{1 packed izve caps, 2 tz id, 3 jagc{1 id,2 ver,3 ?} held, 6 Timestamp, 9 device_country}
- Reply iysr{1 iysq{1 iyju error{1 canonical code,2,3}, 2 int64}, 2 Any(jagm)}. jagm{1 jagl[], 2 iyzo[], 3 jagh[], 4 jage[], 5 Timestamp}
- jagl{1 enum action, 2 string id, 3 int64 version, 4 jagv valuable, 5 enum, 6 int64, 7 jagk}
## Serve (IPayService.getValuables -> ProtoSafeParcelable)
- jaev{1 jaes[], 2 enum jaeu}; jaes{1 jagv, 2 bool, 3 int64, ...}. Wallet: ValuableGroupFactory.fromValuableDataItems(jaev).
- jagv = oneof per pass type (izyx/izxu/izzh/...), passed through untouched.
## Gates seen
- No DroidGuard/attestation on this RPC path; plain OAuth. Capability USE_ATTESTATION_SIGNAL(21) exists but optional.

## Wear Wallet flag delivery

- In Wear Wallet 25.6.732244288, the pass list is gated by boolean `45387747` (default `false`). The `wear_tapandpay` metadata qualifies its namespace with the installed package name.
- `PhenotypeUpdateBackgroundBroadcastReceiver` looks up the broadcast extra verbatim. Sending `wear_tapandpay` caused it to skip the update; sending `wear_tapandpay#com.google.android.apps.walletnfcrel.petalwear` triggers `getConfigurationSnapshotWithToken`. The notifier sends that qualified namespace only in the watch profile.
- `petal_2in1_phone` (emulator-5560): verified that Wallet's own fallback snapshot contains `45387747=true`. This path works without implementing `get_storage_info_api`. No Google account was used for this emulator check.
- macanc: installed the corrected build and observed Wallet request the qualified snapshot. After a cold restart, the Wear Wallet list displayed a card with a points label. Pass-detail display and coverage of other pass types are unverified. The signed build is `out/macanc/PetalMicroG-wear-phenotype.apk`.
- Phone Wallet on the emulator launches and reaches its account selector. Android's `app_search` system service is present; that does not establish support for the separate Play services `APPSEARCH` client. The next check for missing phone pages is to exercise schema setup on the emulator with a dedicated test account and capture the specific failing call.

## Phone Wallet pass decoding

- Phone Wallet 26.46.1021153640 discarded the raw protobuf in both valuables replies with `Not in GZIP format`. `PayService` now compresses the payload at the callback boundary; the on-disk cache format is unchanged.
- With the updated APK on macanc, microG synced 13 passes and Wallet attempted to index 26 pass documents. The Play services AppSearch schema error still appears independently. Pass display in the regular phone Wallet UI is unverified.
- The phone Wallet AppSearch fallback flag was tried separately and did not resolve the session error. It is not included in `out/macanc/PetalMicroG-wallet-passes.apk`.
- macanc: the user confirmed passes are listed away from the home screen. Opening one showed microG's `VIEW_VALUABLE_GROUP` placeholder. Forwarding that action to Wallet's `PASS_TEMPLATE_FRAGMENT` launched Wallet on the emulator with a synthetic ID, but a real pass on macanc sent the action back to microG repeatedly. The forwarding change was reverted and `out/macanc/PetalMicroG-wallet-passes.apk` restored. Do not deploy the `PetalMicroG-wallet-detail.apk` experiment. Pass details still require a working renderer.
- The local renderer build (`out/macanc/PetalMicroG-wallet-local-detail.apk`) is installed on macanc. It shows supported static codes from the current user's cache in a private activity. It does not route back through Wallet. Fixture tests passed for ID matching and dynamic-code suppression; the emulator verified that a shell launch cannot reach the private renderer. A real pass tap on macanc remains to be verified.
- The replacement build (`out/macanc/PetalMicroG-wallet-local-detail-fixed.apk`) is installed on macanc. A real tap from the Back of Wallet list supplied a group ID present in the cache, but the initial decoder failed to match it. The revised decoder reads the ID, display labels, and barcode fields independently. Retesting the same list item confirmed a cache match and successful static barcode rendering. Barcode scanning and home-page pass placement remain unverified.
- Macanc showed the **Passes** heading without entries after **View more**, while the sync still returned 13 passes and Play services AppSearch session creation failed. A revised snapshot refresh delivers flag `45707401`, which enables the phone Wallet client’s Android AppSearch fallback. Emulator Wallet 26.44 saved that flag as enabled. The signed `out/macanc/PetalMicroG-wallet-appsearch-fallback.apk` was installed on macanc. After a cold start from the regular Wallet home screen, tapping **View more** showed selectable pass rows, and a query from a visible pass title returned that pass as a selectable result. Play services AppSearch session creation can still fail before Wallet uses its fallback.
- **View more passes** is a second button inside **View more**. It launches `com.google.android.apps.wallet.pass.list.PASS_LIST` with `PASS_LIST_TYPE=PASSES`, separate from the searchable `BACK_OF_WALLET` screen. Tapping the second button on macanc showed the Passes heading and sort controls but zero rows. The AppSearch fallback test above does not verify this page.
