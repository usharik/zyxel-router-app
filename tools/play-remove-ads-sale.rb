#!/usr/bin/env ruby
# Time-limited discount on the one-time product "remove_ads" (an offer of its purchase option), e.g. a Christmas sale.
#
# Usage:
#   tools/play-remove-ads-sale.rb                                               # list offers as Play has them
#   tools/play-remove-ads-sale.rb christmas-2026 40 2026-12-19 2026-12-26       # 40% off from Dec 19 to Dec 26 00:00 UTC
#   tools/play-remove-ads-sale.rb christmas-2026 off                            # deactivate early
#
# Dates are UTC midnights; the end date is exclusive. The app (1.6.1+) picks the cheapest active offer, shows the
# crossed-out price and announces the sale once per offer id, so every sale needs a new id.
# Uses the Play service-account key at PLAY_STORE_JSON_KEY_PATH (default: android/play-api-key.json).
require "googleauth"
require "json"
require "net/http"

PACKAGE = "com.usharik.routermanager"
PRODUCT_ID = "remove_ads"
PURCHASE_OPTION_ID = "lifetime"
OPTION_API = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/#{PACKAGE}/oneTimeProducts/#{PRODUCT_ID}/purchaseOptions/#{PURCHASE_OPTION_ID}"

def token
  @token ||= begin
    key = ENV["PLAY_STORE_JSON_KEY_PATH"] || File.expand_path("../android/play-api-key.json", __dir__)
    Google::Auth::ServiceAccountCredentials.make_creds(
      json_key_io: File.open(key), scope: "https://www.googleapis.com/auth/androidpublisher",
    ).fetch_access_token!["access_token"]
  end
end

def call(method, url, body = nil)
  uri = URI(url)
  request = Net::HTTP.const_get(method.capitalize).new(uri)
  request["Authorization"] = "Bearer #{token}"
  request["Content-Type"] = "application/json"
  request.body = JSON.generate(body) if body
  response = Net::HTTP.start(uri.host, uri.port, use_ssl: true) { |http| http.request(request) }
  abort "#{method} #{uri.path} -> #{response.code}\n#{response.body}" unless response.is_a?(Net::HTTPSuccess)
  response.body.to_s.empty? ? {} : JSON.parse(response.body)
end

# All arguments are checked before any API call; anything unexpected exits 2 (no dry-run mode: listing is read-only).
USAGE = "usage: #{File.basename($0)} [<offer-id> <percent 1..99> <start YYYY-MM-DD> <end YYYY-MM-DD, exclusive> | <offer-id> off]"
def usage!(reason)
  warn "#{reason}\n#{USAGE}"
  exit 2
end
DATE = /\A\d{4}-\d{2}-\d{2}\z/
case ARGV.size
when 0
when 2 then usage!("second argument must be 'off'") unless ARGV[1] == "off"
when 4
  usage!("percent must be an integer 1..99") unless ARGV[1].match?(/\A\d{1,2}\z/) && (1..99).cover?(ARGV[1].to_i)
  usage!("dates must be YYYY-MM-DD") unless ARGV[2].match?(DATE) && ARGV[3].match?(DATE)
  usage!("end date must be after start date") unless ARGV[3] > ARGV[2]
else usage!("wrong number of arguments")
end
usage!("offer id must be lower-case letters, digits and dashes") if ARGV[0] && !ARGV[0].match?(/\A[a-z0-9][a-z0-9-]{0,62}\z/)

if ARGV.empty?
  puts JSON.pretty_generate(call(:get, "#{OPTION_API}/offers"))
  exit
end

offer_id = ARGV[0]
state_request = ->(kind) {
  { requests: [{ kind => { packageName: PACKAGE, productId: PRODUCT_ID, purchaseOptionId: PURCHASE_OPTION_ID, offerId: offer_id } }] }
}

if ARGV[1] == "off"
  call(:post, "#{OPTION_API}/offers:batchUpdateStates", state_request.call(:deactivateOneTimeProductOfferRequest))
  puts "Deactivated #{offer_id}"
  exit
end

percent = ARGV[1].to_i
start_time, end_time = ARGV[2..3].map { |date| "#{date}T00:00:00Z" }

# The discount applies in every region where the purchase option is sold, against its current regional price.
product = call(:get, "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/#{PACKAGE}/oneTimeProducts/#{PRODUCT_ID}")
option = product.fetch("purchaseOptions").find { |o| o["purchaseOptionId"] == PURCHASE_OPTION_ID }
regions = option.fetch("regionalPricingAndAvailabilityConfigs").select { |r| r["availability"] == "AVAILABLE" }.map do |r|
  { regionCode: r["regionCode"], availability: "AVAILABLE", relativeDiscount: percent / 100.0 }
end
regions_version = product.dig("regionsVersion", "version") ||
  call(:post, "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/#{PACKAGE}/pricing:convertRegionPrices",
       { price: { currencyCode: "USD", units: "1" } }).dig("regionVersion", "version")

call(:post, "#{OPTION_API}/offers:batchUpdate", {
  requests: [{
    oneTimeProductOffer: {
      packageName: PACKAGE,
      productId: PRODUCT_ID,
      purchaseOptionId: PURCHASE_OPTION_ID,
      offerId: offer_id,
      regionalPricingAndAvailabilityConfigs: regions,
      discountedOffer: { startTime: start_time, endTime: end_time },
    },
    updateMask: "regionalPricingAndAvailabilityConfigs,discountedOffer",
    regionsVersion: { version: regions_version },
    allowMissing: true,
  }],
})
puts "Upserted #{offer_id}: -#{percent}% in #{regions.size} regions, #{start_time} .. #{end_time}"

call(:post, "#{OPTION_API}/offers:batchUpdateStates", state_request.call(:activateOneTimeProductOfferRequest))
puts "Activated #{offer_id}"
