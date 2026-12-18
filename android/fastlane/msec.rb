# Msec: shared release helpers for fastlane. Secrets come from Infisical through `scripts/release.sh`
# (= `msec run <slug> -- bundle exec fastlane …`), never from files in the repository.
#
# This file is an IDENTICAL COPY of mobile-secrets/templates/fastlane/msec.rb. Do not edit it in an app
# repository: change the template and copy it again. Usage in a Fastfile:
#
#   require_relative "msec"
#   Msec.require_env!("ANDROID_UPLOAD_KEYSTORE_PATH", "PLAY_STORE_JSON_KEY_PATH")
#   Msec.firebase!(android: "app/google-services.json")
#   Msec.verify_aab!(aab)
#   Msec.play_dry_run(self, package: "com.example", track: "internal", aab: aab) if Msec.dry_run?(options)
#
# Rule for every method here: a secret VALUE is never printed, only names, paths and public fingerprints.
require "base64"
require "fileutils"
require "json"
require "open3"

module Msec
  UI = FastlaneCore::UI
  ROOT = File.expand_path("..", __dir__) # the fastlane project root (parent of fastlane/)
  PLAY_TRACKS = %w[internal alpha beta production].freeze

  module_function

  # Fails with the list of missing variable names (values are never shown).
  def require_env!(*names)
    missing = names.flatten.map(&:to_s).select { |name| ENV[name].to_s.empty? }
    return if missing.empty?

    UI.user_error!("Missing in the environment: #{missing.join(', ')}. Run the lane through scripts/release.sh " \
                   "(it wraps `msec run <slug> -- bundle exec fastlane …` and takes the secrets from Infisical).")
  end

  # dry_run:true on the command line arrives as true or as a string, depending on how the lane was called.
  def dry_run?(options)
    %w[true 1 yes].include?((options || {})[:dry_run].to_s.strip.downcase)
  end

  # Puts the Firebase configs in place. Paths are relative to the fastlane project root (as are AAB paths below).
  # Infisical wins: GOOGLE_SERVICES_JSON_B64 / GOOGLE_SERVICE_INFO_PLIST_B64 overwrite a local file.
  # Without the variable an existing local file is used (with a warning); neither of them is an error.
  # The target must be git-ignored (checked BEFORE writing), so a real config can never be committed.
  def firebase!(android: nil, ios: nil)
    firebase_file(android, "GOOGLE_SERVICES_JSON_B64") { |data| check_google_services!(data) } if android
    firebase_file(ios, "GOOGLE_SERVICE_INFO_PLIST_B64") { |data| check_plist!(data) } if ios
  end

  # The AAB must be signed with the upload key registered in Play: the SHA-256 of its signing certificate
  # has to equal ANDROID_UPLOAD_CERT_SHA256 (Infisical, /apps/<slug>/android). A mismatch means the build was
  # signed with a wrong keystore (debug key, legacy fallback): Play would reject it, so stop here.
  # Never "fix" a mismatch by changing the expected fingerprint.
  def verify_aab!(aab_path)
    require_env!("ANDROID_UPLOAD_CERT_SHA256")
    aab_path = existing_aab!(aab_path)

    out, status = Open3.capture2e("keytool", "-J-Duser.language=en", "-printcert", "-jarfile", aab_path)
    found = out.scan(/SHA-?256:\s*((?:\h{2}:){31}\h{2})/i).flatten.map { |fp| normalize_fingerprint(fp) }.uniq
    UI.user_error!("#{aab_path} is not signed (keytool found no signing certificate)") if !status.success? || found.empty?
    UI.user_error!("#{aab_path} has #{found.size} different signers, expected exactly one") if found.size > 1

    actual = found.first
    unless actual == normalize_fingerprint(ENV["ANDROID_UPLOAD_CERT_SHA256"])
      UI.user_error!("#{aab_path} is signed with the wrong key: certificate SHA-256 #{pretty_fingerprint(actual)[0, 23]}… " \
                     "is not ANDROID_UPLOAD_CERT_SHA256. Stop: the build did not use the upload keystore from Infisical.")
    end
    UI.success("AAB signature matches the upload certificate: #{pretty_fingerprint(actual)[0, 23]}…")
    actual
  end

  # versionCode of an AAB without bundletool: base/manifest/AndroidManifest.xml is a protobuf XmlNode
  # (aapt2 Resources.proto); the root <manifest> element carries android:versionCode as a string attribute.
  # Returns an Integer; fails if the file is not an AAB or has no numeric versionCode.
  def version_code_from_aab(aab_path)
    aab_path = existing_aab!(aab_path)
    manifest, status = Open3.capture2("unzip", "-p", aab_path, "base/manifest/AndroidManifest.xml", binmode: true, err: File::NULL)
    UI.user_error!("#{aab_path}: cannot read base/manifest/AndroidManifest.xml (not an AAB?)") if !status.success? || manifest.empty?

    element = pb_fields(manifest).find { |number, _| number == 1 }&.last # XmlNode.element
    attributes = pb_fields(element.to_s).select { |number, _| number == 4 }.map do |_, attribute| # XmlElement.attribute
      fields = pb_fields(attribute)
      [fields.find { |number, _| number == 2 }&.last.to_s, fields.find { |number, _| number == 3 }&.last.to_s] # name, value
    end
    code = attributes.to_h["versionCode"].to_s
    UI.user_error!("#{aab_path}: no numeric android:versionCode in the bundle manifest") unless code.match?(/\A\d+\z/)
    code.to_i
  end

  # Dry run of a Play upload. `lane` is the Fastfile context: pass `self` from inside a lane.
  #   a) read-only access check: version codes of all standard tracks (proves that the service account sees the
  #      package), prints the highest published versionCode;
  #   b) if the versionCode is above it: upload_to_play_store(validate_only: true).
  #
  # What validate_only guarantees (fastlane 2.242.0, supply/lib/supply/uploader.rb, perform_upload, lines 47-55):
  # supply opens an edit, uploads the AAB into it, updates the track inside the edit and then calls
  # client.validate_current_edit! (edits.validate, supply/lib/supply/client.rb:197) INSTEAD OF
  # client.commit_current_edit! (edits.commit, client.rb:204). An edit that is not committed changes nothing in
  # Play: no release, no artifact in the library; Google drops it when it expires or when the next edit is
  # committed. The edit is left open (supply does not delete it), which is harmless.
  # As a second lock commit_current_edit! is blocked in this process while the dry run is running.
  #
  # Play rejects a versionCode that is already used, so step b) only runs for a new versionCode (taken from
  # `version_code`, otherwise read from the AAB). Returns the highest published versionCode (0 if none).
  def play_dry_run(lane, package:, track:, aab:, version_code: nil, json_key: ENV["PLAY_STORE_JSON_KEY_PATH"], release_status: nil)
    UI.user_error!("PLAY_STORE_JSON_KEY_PATH is not set: run the lane through scripts/release.sh") if json_key.to_s.empty?
    aab = existing_aab!(aab)

    published = PLAY_TRACKS.flat_map do |name|
      lane.google_play_track_version_codes(package_name: package, track: name, json_key: json_key)
    end
    max = published.map(&:to_i).max || 0
    UI.success("Play access OK for #{package}: highest published versionCode is #{max}")

    version_code = (version_code || version_code_from_aab(aab)).to_i
    if version_code <= max
      UI.important("DRY RUN: validation upload skipped. versionCode #{version_code} is not above the published #{max}, " \
                   "and Play rejects a versionCode that is not new. Only the access check was done; bump the version to validate an upload.")
      return max
    end

    extra = release_status ? { release_status: release_status.to_s } : {}
    block_play_commit do
      lane.upload_to_play_store(
        package_name: package, track: track.to_s, aab: aab, json_key: json_key, validate_only: true,
        skip_upload_apk: true, skip_upload_metadata: true, skip_upload_images: true,
        skip_upload_screenshots: true, skip_upload_changelogs: true, **extra
      )
    end
    UI.success("DRY RUN: Play validated versionCode #{version_code} for track #{track}. Nothing was published.")
    max
  end

  # ---- internals -----------------------------------------------------------------------------------------

  # AAB paths may be absolute or relative to the fastlane project root (never to the current directory).
  def existing_aab!(path)
    path = File.expand_path(path.to_s, ROOT)
    UI.user_error!("AAB not found: #{path}") unless File.file?(path)
    path
  end

  def firebase_file(relative, env_name)
    path = File.expand_path(relative, ROOT)
    _, status = Open3.capture2e("git", "-C", ROOT, "check-ignore", "-q", path)
    unless status.success? # also true for a tracked file: git does not report tracked files as ignored
      UI.user_error!("#{relative} is not git-ignored (or is already tracked). Add it to .gitignore and untrack it: " \
                     "Firebase configs come from Infisical and must never be committed.")
    end

    encoded = ENV[env_name].to_s
    if encoded.empty?
      UI.user_error!("#{relative} is missing and #{env_name} is not set: run the lane through scripts/release.sh") unless File.file?(path)
      UI.important("#{env_name} is not set: using the local file #{relative}")
      yield File.binread(path)
    else
      data = Base64.decode64(encoded)
      yield data # validate before the existing file is replaced
      FileUtils.mkdir_p(File.dirname(path))
      File.binwrite(path, data, perm: 0o600)
      File.chmod(0o600, path)
      UI.message("#{relative} written from #{env_name}")
    end
  end

  def check_google_services!(data)
    json = begin
      JSON.parse(data)
    rescue JSON::ParserError
      UI.user_error!("google-services.json is not valid JSON (check GOOGLE_SERVICES_JSON_B64 in Infisical)")
    end
    packages = Array(json["client"]).map { |client| client.dig("client_info", "android_client_info", "package_name") }.compact
    UI.user_error!("google-services.json has no Android client") if packages.empty?
    expected = ENV["ANDROID_PACKAGE_NAME"].to_s
    return if expected.empty? || packages.include?(expected)

    UI.user_error!("google-services.json is for #{packages.join(', ')}, not for #{expected} (ANDROID_PACKAGE_NAME)")
  end

  def check_plist!(data)
    bundle_id, status = Open3.capture2("plutil", "-extract", "BUNDLE_ID", "raw", "-o", "-", "-", stdin_data: data, binmode: true, err: File::NULL)
    UI.user_error!("GoogleService-Info.plist is not a valid Firebase plist (check GOOGLE_SERVICE_INFO_PLIST_B64 in Infisical)") unless status.success?
    expected = ENV["IOS_BUNDLE_ID"].to_s
    return if expected.empty? || bundle_id.strip == expected

    UI.user_error!("GoogleService-Info.plist is for #{bundle_id.strip}, not for #{expected} (IOS_BUNDLE_ID)")
  end

  def normalize_fingerprint(text)
    text.to_s.gsub(/[^0-9a-fA-F]/, "").upcase
  end

  def pretty_fingerprint(hex)
    hex.scan(/../).join(":")
  end

  # Minimal protobuf reader: [[field number, value], …]; value is an Integer (varint) or a binary String.
  def pb_fields(bytes)
    bytes = bytes.b
    fields = []
    position = 0
    varint = lambda do
      value = shift = 0
      loop do
        byte = bytes.getbyte(position) or raise ArgumentError, "truncated protobuf"
        position += 1
        value |= (byte & 0x7f) << shift
        return value if byte < 0x80

        shift += 7
      end
    end
    while position < bytes.bytesize
      key = varint.call
      case key & 7
      when 0 then fields << [key >> 3, varint.call]
      when 1 then position += 8
      when 5 then position += 4
      when 2
        length = varint.call
        fields << [key >> 3, bytes.byteslice(position, length)]
        position += length
      else raise ArgumentError, "unsupported protobuf wire type #{key & 7}"
      end
    end
    fields
  end

  # Makes Supply::Client#commit_current_edit! raise while the block runs (belt and braces for validate_only).
  def block_play_commit
    require "supply"
    Supply::Client.prepend(NoCommit) unless Supply::Client.ancestors.include?(NoCommit)
    NoCommit.active = true
    yield
  ensure
    NoCommit.active = false
  end

  module NoCommit
    class << self
      attr_accessor :active
    end

    def commit_current_edit!
      FastlaneCore::UI.user_error!("DRY RUN: committing a Play edit is blocked") if NoCommit.active
      super
    end
  end
end
