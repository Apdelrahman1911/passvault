#!/usr/bin/env ruby
# Upload a signed PassVault IPA to App Store Connect through the REST Build Uploads API.
#
# Replaces Transporter/altool (macOS-only behind fastlane's upload_to_testflight) on the
# ubuntu-24.04 store job: POST /v1/buildUploads, POST /v1/buildUploadFiles, the returned
# uploadOperations (each a byte range PUT to Apple's upload URL), PATCH the file as uploaded
# with its MD5 checksum, then poll the build upload until App Store Connect has processed
# the delivery (COMPLETE) or rejected it (FAILED, with Apple's error messages).
# fastlane then distributes the processed build with `distribute_only: true`.
#
# Environment: ASC_KEY_ID, ASC_ISSUER_ID, ASC_PRIVATE_KEY_BASE64 (or ASC_PRIVATE_KEY_FILE),
# APP_STORE_APP_ID, IOS_IPA_PATH, APP_VERSION, BUILD_NUMBER. Optional:
# PASSVAULT_ASC_UPLOAD_TIMEOUT_SECONDS (default 2700).

require "base64"
require "digest"
require "json"
require "net/http"
require "openssl"
require "uri"

API_ROOT = "https://api.appstoreconnect.apple.com".freeze

def required(name)
  value = ENV[name].to_s
  abort("#{name} is required for the App Store Connect upload.") if value.empty?
  value
end

def base64url(value)
  Base64.urlsafe_encode64(value, padding: false)
end

def jose_signature(der_signature)
  integers = OpenSSL::ASN1.decode(der_signature).value.map(&:value)
  raise "Unexpected ECDSA signature" unless integers.length == 2

  integers.map { |integer| [integer.to_s(16).rjust(64, "0")].pack("H*") }.join
end

def private_key
  pem = if ENV["ASC_PRIVATE_KEY_FILE"].to_s.empty?
          Base64.strict_decode64(required("ASC_PRIVATE_KEY_BASE64"))
        else
          File.binread(ENV.fetch("ASC_PRIVATE_KEY_FILE"))
        end
  key = OpenSSL::PKey.read(pem)
  unless key.is_a?(OpenSSL::PKey::EC) && key.private? && key.group.curve_name == "prime256v1"
    raise "The App Store Connect key must be an ES256 private key"
  end
  key
ensure
  pem&.replace("\0" * pem.bytesize)
end

class AppStoreConnect
  def initialize(key_id, issuer_id, key)
    @key_id = key_id
    @issuer_id = issuer_id
    @key = key
    @token_expiry = 0
  end

  def token
    now = Time.now.to_i
    if now >= @token_expiry - 60
      header = { alg: "ES256", kid: @key_id, typ: "JWT" }
      payload = { iss: @issuer_id, iat: now, exp: now + 1_200, aud: "appstoreconnect-v1" }
      input = [base64url(JSON.generate(header)), base64url(JSON.generate(payload))].join(".")
      @token = [input, base64url(jose_signature(@key.sign("SHA256", input)))].join(".")
      @token_expiry = now + 1_200
    end
    @token
  end

  def request(method, path, payload = nil)
    uri = URI("#{API_ROOT}#{path}")
    request = Net::HTTP.const_get(method.to_s.capitalize).new(uri)
    request["Authorization"] = "Bearer #{token}"
    if payload
      request["Content-Type"] = "application/json"
      request.body = JSON.generate(payload)
    end
    response = Net::HTTP.start(uri.host, uri.port, use_ssl: true, open_timeout: 30, read_timeout: 120) do |http|
      http.request(request)
    end
    unless response.code.start_with?("2")
      errors = begin
        JSON.parse(response.body).fetch("errors", []).map { |error| error.values_at("code", "detail").compact.join(": ") }
      rescue JSON::ParserError
        []
      end
      raise "App Store Connect #{method.upcase} #{path.split("?").first} returned HTTP #{response.code}" \
            "#{errors.empty? ? "" : " (#{errors.join("; ")})"}"
    end
    response.body.to_s.empty? ? {} : JSON.parse(response.body)
  end
end

def upload_part(operation, file)
  uri = URI(operation.fetch("url"))
  raise "Unexpected upload URL scheme" unless uri.scheme == "https"

  offset = Integer(operation.fetch("offset"))
  length = Integer(operation.fetch("length"))
  file.seek(offset)
  body = file.read(length)
  raise "The IPA ended before the requested upload range" unless body&.bytesize == length

  attempts = 0
  begin
    attempts += 1
    request = Net::HTTPGenericRequest.new(operation.fetch("method").upcase, true, true, uri)
    Array(operation["requestHeaders"]).each { |header| request[header.fetch("name")] = header.fetch("value") }
    request.body = body
    response = Net::HTTP.start(uri.host, uri.port, use_ssl: true, open_timeout: 30, read_timeout: 300) do |http|
      http.request(request)
    end
    raise "upload part returned HTTP #{response.code}" unless response.code.start_with?("2")
  rescue StandardError => error
    raise "An IPA upload part failed after #{attempts} attempts: #{error.message}" if attempts >= 5

    sleep(3 * attempts)
    retry
  end
end

def upload_state(attributes)
  state = attributes["state"]
  state = state["state"] if state.is_a?(Hash)
  state.to_s
end

def upload_messages(attributes)
  state = attributes["state"]
  return [] unless state.is_a?(Hash)

  %w[errors warnings].flat_map do |kind|
    Array(state[kind]).map { |item| "#{kind.chomp("s")}: #{item.is_a?(Hash) ? item.values_at("code", "description").compact.join(" ") : item}" }
  end
end

ipa_path = required("IOS_IPA_PATH")
abort("The signed IPA is missing or unsafe.") unless File.file?(ipa_path) && !File.symlink?(ipa_path)
app_id = required("APP_STORE_APP_ID")
version = required("APP_VERSION")
build_number = required("BUILD_NUMBER")
abort("APP_STORE_APP_ID must be numeric.") unless app_id.match?(/\A[0-9]{1,20}\z/)
abort("APP_VERSION must be canonical X.Y.Z.") unless version.match?(/\A(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)\z/)
abort("BUILD_NUMBER must be an App Store build number.") unless build_number.match?(/\A[1-9]\d{0,9}\z/)
timeout = Integer(ENV.fetch("PASSVAULT_ASC_UPLOAD_TIMEOUT_SECONDS", "2700"))

client = AppStoreConnect.new(required("ASC_KEY_ID"), required("ASC_ISSUER_ID"), private_key)
size = File.size(ipa_path)
md5 = Digest::MD5.file(ipa_path).hexdigest

build_upload = client.request(:post, "/v1/buildUploads", {
  data: {
    type: "buildUploads",
    attributes: { cfBundleShortVersionString: version, cfBundleVersion: build_number, platform: "IOS" },
    relationships: { app: { data: { type: "apps", id: app_id } } },
  },
}).fetch("data")
puts "Created App Store Connect build upload #{build_upload.fetch("id")} for #{version} (#{build_number})."

upload_file = client.request(:post, "/v1/buildUploadFiles", {
  data: {
    type: "buildUploadFiles",
    attributes: { assetType: "ASSET", fileName: File.basename(ipa_path), fileSize: size, uti: "com.apple.ipa" },
    relationships: { buildUpload: { data: { type: "buildUploads", id: build_upload.fetch("id") } } },
  },
}).fetch("data")
operations = Array(upload_file.dig("attributes", "uploadOperations"))
abort("App Store Connect returned no upload operations.") if operations.empty?

File.open(ipa_path, "rb") do |file|
  operations.each_with_index do |operation, index|
    upload_part(operation, file)
    puts "Uploaded part #{index + 1}/#{operations.length}."
  end
end

client.request(:patch, "/v1/buildUploadFiles/#{upload_file.fetch("id")}", {
  data: {
    type: "buildUploadFiles",
    id: upload_file.fetch("id"),
    attributes: { sourceFileChecksums: { file: { hash: md5, algorithm: "MD5" } }, uploaded: true },
  },
})
puts "Committed #{File.basename(ipa_path)} (#{size} bytes, MD5 #{md5})."

deadline = Time.now + timeout
loop do
  attributes = client.request(:get, "/v1/buildUploads/#{build_upload.fetch("id")}").dig("data", "attributes") || {}
  state = upload_state(attributes)
  upload_messages(attributes).each { |message| warn message }
  case state
  when "COMPLETE"
    puts "App Store Connect accepted build #{version} (#{build_number})."
    break
  when "FAILED"
    abort("App Store Connect rejected build #{version} (#{build_number}).")
  end
  abort("App Store Connect did not finish the build upload within #{timeout} seconds (state #{state}).") if Time.now >= deadline
  puts "Build upload state: #{state.empty? ? "pending" : state}."
  sleep(30)
end
