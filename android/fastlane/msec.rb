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
#   lane :deploy do |options|
#     opts = Msec.lane_options!(options, :track)   # first line of every lane: unknown options stop the lane
#     Msec.play_dry_run(self, package: "com.example", track: opts[:track], aab: aab) if opts[:dry_run]
#
# Rule for every method here: a secret VALUE is never printed, only names, paths and public fingerprints.
require "base64"
require "fileutils"
require "json"
require "open3"
require "securerandom"
require "tmpdir"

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

  # FIRST LINE OF EVERY LANE: `opts = Msec.lane_options!(options, :track, :rollout)`, then use `opts`, not `options`.
  # A whitelist that FAILS CLOSED. fastlane hands every key:value of the command line to the lane, whatever the key
  # is, so a lane that only looks for the keys it knows silently ignores a typo, and `dryRun:true` or `dryrun:true`
  # used to become a real upload.
  #   - `allowed` is the exact list of option names the lane supports; `dry_run` is always allowed in addition;
  #   - a key that is not in the list stops the lane with the list of the allowed options;
  #   - a key that is a spelling of dry_run (dryRun, dryrun, DRY_RUN, dry-run: see dry_run_key?) but is not exactly
  #     `dry_run` stops the lane with its own message;
  #   - the same option under a symbol and a string key with different values stops the lane;
  #   - the dry_run value is checked by dry_run? (so `dry_run:treu` stops the lane too).
  # Returns a FROZEN Hash with symbol keys: the given options plus :dry_run, which is always present and is
  # true or false. Keys and values are options, not secrets: the keys are printed (shortened), the values are not.
  def lane_options!(options, *allowed)
    options = {} if options.nil?
    UI.user_error!("Lane options must be a Hash, got #{options.class}. Nothing was uploaded.") unless options.respond_to?(:each_pair)
    allowed = (allowed.flatten.map { |name| name.to_s.to_sym } + [:dry_run]).uniq
    supported = allowed.map { |name| "#{name}:" }.join(", ")
    result = {}
    options.each_pair do |key, value|
      name = key.to_s
      shown = name[0, 40].inspect
      if name != "dry_run" && dry_run_key?(name)
        UI.user_error!("Option #{shown} is not understood: the dry-run option is spelled exactly dry_run:true / dry_run:false. " \
                       "Nothing was uploaded.")
      end
      unless allowed.include?(name.to_sym)
        UI.user_error!("Unknown option #{shown} for this lane. Supported options: #{supported}. Nothing was uploaded.")
      end
      next if name == "dry_run" # checked as a whole by dry_run? below

      if result.key?(name.to_sym) && result[name.to_sym] != value
        UI.user_error!("Option #{shown} is given twice (symbol and string key) with different values. Nothing was uploaded.")
      end
      result[name.to_sym] = value
    end
    result[:dry_run] = dry_run?(options)
    result.freeze
  end

  # dry_run:true on the command line arrives as true or as a string, depending on how the lane was called.
  # FAILS CLOSED: only true / "true" / "1" / "yes" mean a dry run and only an absent option, nil, false / "false" /
  # "0" / "no" mean a real run. Anything else (a typo such as dry_run:treu, "on", an empty value, a symbol and a
  # string key that disagree) stops the lane instead of silently selecting the real upload. So does a misspelled
  # KEY (dryRun:true, dryrun:true, DRY_RUN:true …): it would otherwise be an ignored option, i.e. a real upload.
  # Lanes normally do not call this directly: they read `opts[:dry_run]` from lane_options!.
  def dry_run?(options)
    options = {} if options.nil?
    UI.user_error!("dry_run: lane options must be a Hash, got #{options.class}") unless options.respond_to?(:key?)
    wrong = options.respond_to?(:keys) ? options.keys.find { |key| key.to_s != "dry_run" && dry_run_key?(key) } : nil
    if wrong
      UI.user_error!("Option #{wrong.to_s[0, 40].inspect} is not understood: the dry-run option is spelled exactly " \
                     "dry_run:true / dry_run:false. Nothing was uploaded.")
    end
    values = [:dry_run, "dry_run"].select { |key| options.key?(key) }.map { |key| dry_run_value(options[key]) }
    UI.user_error!("dry_run is given twice (symbol and string key) with different values; nothing was uploaded") if values.uniq.size > 1
    values.first || false
  end

  # True for every spelling of the dry-run option name: letters and digits only, lower case, must give "dryrun"
  # (dry_run, dryRun, dryrun, DRY_RUN, dry-run, "dry run" …). Only the exact `dry_run` is accepted as an option.
  def dry_run_key?(key)
    key.to_s.downcase.gsub(/[^a-z0-9]/, "") == "dryrun"
  end

  def dry_run_value(value)
    return false if value.nil?

    case value.to_s.strip.downcase
    when "true", "1", "yes" then true
    when "false", "0", "no" then false
    else
      UI.user_error!("Invalid dry_run value #{value.to_s[0, 20].inspect}: use dry_run:true or dry_run:false. " \
                     "Nothing was uploaded.")
    end
  end

  # Puts the Firebase configs in place. Paths are relative to the fastlane project root (as are AAB paths below).
  # Infisical wins: GOOGLE_SERVICES_JSON_B64 / GOOGLE_SERVICE_INFO_PLIST_B64 overwrite a local file.
  # Without the variable an existing local file is used (with a warning); neither of them is an error.
  # The target must be git-ignored (checked BEFORE writing), so a real config can never be committed. It must lie
  # inside the project root and neither it nor a directory on the way may be a symlink; the file is replaced
  # atomically (new 0600 temp file in the same directory + rename), never written through an existing link.
  def firebase!(android: nil, ios: nil)
    firebase_file(android, "GOOGLE_SERVICES_JSON_B64") { |data| check_google_services!(data) } if android
    firebase_file(ios, "GOOGLE_SERVICE_INFO_PLIST_B64") { |data| check_plist!(data) } if ios
  end

  # The AAB must be signed with the upload key registered in Play: the SHA-256 of its signing certificate
  # has to equal ANDROID_UPLOAD_CERT_SHA256 (Infisical, /apps/<slug>/android). A mismatch means the build was
  # signed with a wrong keystore (debug key, legacy fallback): Play would reject it, so stop here.
  # Never "fix" a mismatch by changing the expected fingerprint.
  #
  # What is checked (AAB_VERIFIER below, java.util.jar.JarFile with verification on): every entry is read to the
  # end, so its digest is compared with the signed manifest; every entry except the signature files in META-INF/
  # must be signed, by exactly one signer; all entries must have the same signer; the SHA-256 of that signer's
  # LEAF certificate (not of other certificates in its chain) must be the expected one.
  # `jarsigner -verify -strict` cannot be used: it rejects every bundletool-built AAB ("signed in JarFile but is not
  # signed in JarInputStream", the manifest is not the first zip entry) and self-signed upload certificates.
  def verify_aab!(aab_path)
    require_env!("ANDROID_UPLOAD_CERT_SHA256")
    expected = normalize_fingerprint(ENV["ANDROID_UPLOAD_CERT_SHA256"])
    UI.user_error!("ANDROID_UPLOAD_CERT_SHA256 is not a SHA-256 fingerprint (64 hex digits expected)") unless expected.size == 64
    aab_path = existing_aab!(aab_path)

    report = aab_signature_report(aab_path)
    payload, unsigned, several = %w[payload unsigned multi].map { |key| report[key].first.to_i }
    leaves = report["leaf"].map { |fp| normalize_fingerprint(fp) }.uniq
    UI.user_error!("#{aab_path} is not signed (no signed entry found)") if payload.zero? || leaves.empty?
    if unsigned.positive?
      UI.user_error!("#{aab_path} is not fully signed: #{unsigned} of #{payload} entries have no valid signature " \
                     "(first: #{report['first_unsigned'].first}). Stop: the bundle was changed after signing.")
    end
    if several.positive? || leaves.size > 1
      UI.user_error!("#{aab_path} has #{[leaves.size, 2].max} different signers, expected exactly one")
    end

    actual = leaves.first
    unless actual == expected
      UI.user_error!("#{aab_path} is signed with the wrong key: certificate SHA-256 #{pretty_fingerprint(actual)[0, 23]}… " \
                     "is not ANDROID_UPLOAD_CERT_SHA256. Stop: the build did not use the upload keystore from Infisical.")
    end
    UI.success("AAB signature verified (#{payload} entries, one signer) and matches the upload certificate: " \
               "#{pretty_fingerprint(actual)[0, 23]}…")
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

  # Second lock for a dry run of any lane that talks to Play through supply (upload_to_play_store with
  # validate_only: true, track promotion, metadata …): while the block runs, Supply::Client#commit_current_edit!
  # raises "DRY RUN: committing a Play edit is blocked", so an edit can be opened, filled and validated but never
  # committed, even if an option of the action was wrong. play_dry_run uses it itself; call it from a lane as
  #   Msec.block_play_commit { upload_to_play_store(validate_only: true, …) }
  # It covers only supply in this process: not other Play clients, child processes (own scripts) or App Store Connect.
  # Returns the value of the block; the lock is released when the block ends, also on an error.
  def block_play_commit
    require "supply"
    Supply::Client.prepend(NoCommit) unless Supply::Client.ancestors.include?(NoCommit)
    NoCommit.active = true
    yield
  ensure
    NoCommit.active = false
  end

  # ---- internals -----------------------------------------------------------------------------------------

  # AAB paths may be absolute or relative to the fastlane project root (never to the current directory).
  def existing_aab!(path)
    path = File.expand_path(path.to_s, ROOT)
    UI.user_error!("AAB not found: #{path}") unless File.file?(path)
    path
  end

  def firebase_file(relative, env_name)
    path = File.expand_path(relative.to_s, ROOT)
    UI.user_error!("#{relative} is outside the project root #{ROOT}") unless path.start_with?(ROOT + File::SEPARATOR)
    encoded = ENV[env_name].to_s
    refuse_links!(path, relative) unless encoded.empty? # the file is going to be written
    _, status = Open3.capture2e("git", "-C", ROOT, "check-ignore", "-q", "--", path)
    unless status.success? # 1 = not ignored (git also answers that for a tracked file), 128 = git error
      UI.user_error!("#{relative} is not git-ignored (or is already tracked, or git failed with status #{status.exitstatus}). " \
                     "Add it to .gitignore and untrack it: Firebase configs come from Infisical and must never be committed.")
    end

    if encoded.empty?
      UI.user_error!("#{relative} is missing and #{env_name} is not set: run the lane through scripts/release.sh") unless File.file?(path)
      UI.important("#{env_name} is not set: using the local file #{relative}")
      yield File.binread(path)
    else
      data = begin
        Base64.strict_decode64(encoded.gsub(/\s+/, ""))
      rescue ArgumentError
        UI.user_error!("#{env_name} is not valid base64 (check the value in Infisical)")
      end
      yield data # validate before the existing file is replaced
      replace_file!(path, relative, data)
      UI.message("#{relative} written from #{env_name}")
    end
  end

  # A file inside ROOT is never written through a link: no directory between ROOT and the file may be a symlink,
  # and the destination may only be absent or a regular file.
  def refuse_links!(path, relative)
    walked = ROOT
    File.dirname(path).delete_prefix(ROOT).split(File::SEPARATOR).reject(&:empty?).each do |part|
      walked = File.join(walked, part)
      UI.user_error!("#{relative}: #{walked} is a symlink; refusing to write a Firebase config through a link") if File.symlink?(walked)
      UI.user_error!("#{relative}: #{walked} is not a directory") if File.exist?(walked) && !File.directory?(walked)
    end
    UI.user_error!("#{relative} is a symlink; refusing to write a Firebase config through a link. Remove the link.") if File.symlink?(path)
    UI.user_error!("#{relative} exists and is not a regular file") if File.exist?(path) && !File.file?(path)
  end

  # Replaces `path` with `data`: the content goes into a newly created 0600 file in the same directory, which is
  # then renamed over the destination (atomic; an existing hard link or symlink is replaced, not written through).
  def replace_file!(path, relative, data)
    refuse_links!(path, relative)
    directory = File.dirname(path)
    FileUtils.mkdir_p(directory)
    temp = File.join(directory, ".#{File.basename(path)}.msec-#{SecureRandom.hex(8)}.tmp")
    begin
      File.open(temp, File::WRONLY | File::CREAT | File::EXCL | File::NOFOLLOW, 0o600) do |file|
        file.binmode
        file.write(data)
        file.fsync
      end
      File.chmod(0o600, temp)
      File.rename(temp, path)
    ensure
      FileUtils.rm_f(temp)
    end
  end

  # Runs AAB_VERIFIER with the JDK's single-file source launcher (JDK 11+; the Android build needs a JDK anyway).
  # Returns { "payload" => ["123"], "unsigned" => ["0"], "multi" => ["0"], "leaf" => ["<hex>", …], … }.
  def aab_signature_report(aab_path)
    java = ENV["JAVA_HOME"].to_s.empty? ? "java" : File.join(ENV["JAVA_HOME"], "bin", "java")
    out, status = Dir.mktmpdir("msec-aab") do |dir|
      source = File.join(dir, "MsecAabVerify.java")
      File.write(source, AAB_VERIFIER)
      begin
        Open3.capture2e(java, source, aab_path)
      rescue SystemCallError => e
        UI.user_error!("Cannot verify the AAB signature: #{java} did not start (#{e.class}). A JDK 11+ is required.")
      end
    end
    report = Hash.new { |hash, key| hash[key] = [] }
    out.each_line { |line| (match = line.match(/\A([a-z_]+)=(.*)$/)) && report[match[1]] << match[2].strip }
    if report.key?("error")
      UI.user_error!("#{aab_path} failed signature verification: #{report['error'].first}. Stop: the bundle is not intact.")
    end
    unless status.success? && report["done"] == ["1"]
      UI.user_error!("Cannot verify the AAB signature: `#{java} MsecAabVerify.java` failed with status #{status.exitstatus} " \
                     "(a JDK 11+ is required): #{out.lines.first.to_s.strip[0, 200]}")
    end
    report
  end

  AAB_VERIFIER = <<~'JAVA'
    import java.io.File;
    import java.io.InputStream;
    import java.security.CodeSigner;
    import java.security.MessageDigest;
    import java.util.Enumeration;
    import java.util.Locale;
    import java.util.Set;
    import java.util.TreeSet;
    import java.util.jar.JarEntry;
    import java.util.jar.JarFile;

    public class MsecAabVerify {
      static boolean signatureFile(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("META-INF/") || upper.indexOf('/', 9) >= 0) return false;
        return upper.equals("META-INF/MANIFEST.MF") || upper.startsWith("META-INF/SIG-") || upper.endsWith(".SF")
            || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC");
      }

      static String printable(String name) {
        String clean = name.replaceAll("[^ -~]", "?");
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
      }

      public static void main(String[] args) throws Exception {
        Set<String> leaves = new TreeSet<>();
        int payload = 0, unsigned = 0, multi = 0;
        String firstUnsigned = null;
        byte[] buffer = new byte[1 << 16];
        try (JarFile jar = new JarFile(new File(args[0]), true)) {
          if (jar.getManifest() == null) {
            System.out.println("payload=0");
            System.out.println("done=1");
            return;
          }
          for (Enumeration<JarEntry> entries = jar.entries(); entries.hasMoreElements();) {
            JarEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            try (InputStream in = jar.getInputStream(entry)) {
              while (in.read(buffer) != -1) { } // signers are known only after the entry was read to the end
            } catch (SecurityException e) {
              System.out.println("error=entry " + printable(entry.getName()) + " does not match its signed digest");
              System.exit(2);
            }
            if (signatureFile(entry.getName())) continue;
            payload++;
            CodeSigner[] signers = entry.getCodeSigners();
            if (signers == null || signers.length == 0) {
              unsigned++;
              if (firstUnsigned == null) firstUnsigned = printable(entry.getName());
              continue;
            }
            if (signers.length > 1) multi++;
            for (CodeSigner signer : signers) {
              byte[] leaf = signer.getSignerCertPath().getCertificates().get(0).getEncoded();
              StringBuilder hex = new StringBuilder();
              for (byte b : MessageDigest.getInstance("SHA-256").digest(leaf)) hex.append(String.format("%02X", b));
              leaves.add(hex.toString());
            }
          }
        } catch (java.io.IOException e) {
          System.out.println("error=not a readable zip/AAB (" + e.getClass().getSimpleName() + ")");
          System.exit(2);
        }
        System.out.println("payload=" + payload);
        System.out.println("unsigned=" + unsigned);
        System.out.println("multi=" + multi);
        if (firstUnsigned != null) System.out.println("first_unsigned=" + firstUnsigned);
        for (String leaf : leaves) System.out.println("leaf=" + leaf);
        System.out.println("done=1");
      }
    }
  JAVA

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

  # The prepended guard behind block_play_commit.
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
