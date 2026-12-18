#!/usr/bin/env ruby
# Creates or updates the one-time Play product "remove_ads" and activates it.
#
# Usage:
#   tools/play-remove-ads-product.rb            # show the product as Play has it
#   tools/play-remove-ads-product.rb 2.99       # upsert with a USD base price, converted to every region
#
# Uses the Play service-account key at PLAY_STORE_JSON_KEY_PATH, which android/scripts/release.sh takes from Infisical:
#   android/scripts/release.sh android product price:2.99
# Fastlane does not cover the monetization.onetimeproducts API, hence this script.
if ARGV.size > 1 || (ARGV.size == 1 && ARGV[0] !~ /\A\d+(\.\d{1,2})?\z/)
  warn "usage: #{File.basename($0)} [<usd price, e.g. 2.99>]  (no other arguments; no dry-run mode: use the product lane)"
  exit 2
end

require "googleauth"
require "json"
require "net/http"

PACKAGE = "com.usharik.routermanager"
PRODUCT_ID = "remove_ads" # keep in sync with REMOVE_ADS_PRODUCT_ID in the app
PURCHASE_OPTION_ID = "lifetime"
API = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/#{PACKAGE}"

LISTINGS = {
  "en-US" => ["Remove ads", "Removes the banner and full-screen ads forever. One-time purchase."],
  "ru-RU" => ["Отключить рекламу", "Навсегда убирает баннер и полноэкранную рекламу. Разовая покупка."],
  "uk" => ["Вимкнути рекламу", "Назавжди прибирає банер і повноекранну рекламу. Разова покупка."],
  "cs-CZ" => ["Vypnout reklamy", "Natrvalo odstraní banner i celoobrazovkové reklamy. Jednorázový nákup."],
  "de-DE" => ["Werbung entfernen", "Entfernt Banner und Vollbildwerbung dauerhaft. Einmaliger Kauf."],
}.freeze

def token
  key = ENV["PLAY_STORE_JSON_KEY_PATH"].to_s
  abort("PLAY_STORE_JSON_KEY_PATH is not set: run through android/scripts/release.sh android product") if key.empty?
  Google::Auth::ServiceAccountCredentials.make_creds(
    json_key_io: File.open(key), scope: "https://www.googleapis.com/auth/androidpublisher",
  ).fetch_access_token!["access_token"]
end

# missing_ok: a 404 answer returns nil instead of aborting (every other error still aborts).
def call(method, url, body = nil, missing_ok: false)
  uri = URI(url)
  request = Net::HTTP.const_get(method.capitalize).new(uri)
  request["Authorization"] = "Bearer #{token}"
  request["Content-Type"] = "application/json"
  request.body = JSON.generate(body) if body
  response = Net::HTTP.start(uri.host, uri.port, use_ssl: true) { |http| http.request(request) }
  return nil if missing_ok && response.is_a?(Net::HTTPNotFound)

  abort "#{method} #{uri.path} -> #{response.code}\n#{response.body}" unless response.is_a?(Net::HTTPSuccess)
  response.body.to_s.empty? ? {} : JSON.parse(response.body)
end

def money(currency, amount)
  units, fraction = format("%.2f", amount).split(".")
  { currencyCode: currency, units: units, nanos: fraction.to_i * 10_000_000 }
end

if ARGV.empty?
  product = call(:get, "#{API}/oneTimeProducts/#{PRODUCT_ID}", missing_ok: true)
  puts(product ? JSON.pretty_generate(product) : "Product #{PRODUCT_ID} does not exist in Play yet: a run with a price would create it.")
  exit
end

usd = Float(ARGV[0])
converted = call(:post, "#{API}/pricing:convertRegionPrices", { price: money("USD", usd) })
regional = converted.fetch("convertedRegionPrices").values.map do |region|
  { regionCode: region["regionCode"], price: region["price"], availability: "AVAILABLE" }
end
other = converted["convertedOtherRegionsPrice"] || {}

product = {
  packageName: PACKAGE,
  productId: PRODUCT_ID,
  listings: LISTINGS.map { |language, (title, description)| { languageCode: language, title: title, description: description } },
  purchaseOptions: [{
    purchaseOptionId: PURCHASE_OPTION_ID,
    buyOption: { legacyCompatible: true, multiQuantityEnabled: false },
    regionalPricingAndAvailabilityConfigs: regional,
    newRegionsConfig: {
      availability: "AVAILABLE",
      usdPrice: other["usdPrice"] || money("USD", usd),
      eurPrice: other["eurPrice"] || money("EUR", usd),
    },
  }],
}
query = URI.encode_www_form(
  allowMissing: true,
  updateMask: "listings,purchaseOptions",
  "regionsVersion.version" => converted.dig("regionVersion", "version"),
  latencyTolerance: "PRODUCT_UPDATE_LATENCY_TOLERANCE_LATENCY_SENSITIVE",
)
call(:patch, "#{API}/onetimeproducts/#{PRODUCT_ID}?#{query}", product)
puts "Upserted #{PRODUCT_ID}: #{regional.size} regions, base USD #{format('%.2f', usd)}"

call(:post, "#{API}/oneTimeProducts/#{PRODUCT_ID}/purchaseOptions:batchUpdateStates", {
  requests: [{
    activatePurchaseOptionRequest: {
      packageName: PACKAGE,
      productId: PRODUCT_ID,
      purchaseOptionId: PURCHASE_OPTION_ID,
      latencyTolerance: "PRODUCT_UPDATE_LATENCY_TOLERANCE_LATENCY_SENSITIVE",
    },
  }],
})
puts "Activated purchase option #{PURCHASE_OPTION_ID}"
