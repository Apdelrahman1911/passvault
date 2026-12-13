#!/usr/bin/env ruby
# Static boundary regressions only: no key material, signing or native execution.
require "tmpdir"
require "open3"
require "rbconfig"

root = File.expand_path("..", __dir__)
importer = File.read(File.join(__dir__, "import-apple-signing-certificate.sh"))
helper = File.read(File.join(__dir__, "import-apple-key-from-stdin.py"))
cases = [
  ["buffered importer accepted", importer, helper, true],
  ["password fd required", importer.sub("-passin fd:3", "-passin pass:fixture"), helper, false],
  ["buffered helper required", importer.sub("import-apple-key-from-stdin.py", "other-helper.py"), helper, false],
  ["non-extractability required", importer, helper.sub('"-x",', ""), false],
  ["password argv refused", importer, helper.sub('"-x",', '"-x", "-P", "fixture",'), false],
  ["additional trusted tool refused", importer, helper.sub('"-T", "/usr/bin/codesign",', '"-T", "/usr/bin/codesign", "-T", "/bin/sh",'), false],
  ["stdin descriptor required", importer, helper.sub("stdin=reader", "stdin=None"), false],
]
Dir.mktmpdir("passvault-signing-boundary.") do |temporary|
  importer_path = File.join(temporary, "importer.sh")
  helper_path = File.join(temporary, "helper.py")
  cases.each do |name, shell_source, helper_source, expected|
    if !expected && shell_source == importer && helper_source == helper
      abort("Fixture mutation not applied: #{name}")
    end
    File.write(importer_path, shell_source)
    File.write(helper_path, helper_source)
    stdout, stderr, status = Open3.capture3(
      RbConfig.ruby, File.join(__dir__, "validate-apple-signing-secret-boundary.rb"),
      File.join(root, ".github/workflows/release.yml"),
      File.join(root, ".github/workflows/mobile-store-release.yml"),
      importer_path, File.join(__dir__, "verify-ios-release-signing.sh"), helper_path,
    )
    abort("FAIL #{name}: #{stdout}#{stderr}") unless status.success? == expected
    puts "PASS #{name}"
  end
end

# Linux-hosted rcodesign signing: the workflows must keep the stdin-only identity stager.
release = File.read(File.join(root, ".github/workflows/release.yml"))
mobile = File.read(File.join(root, ".github/workflows/mobile-store-release.yml"))
stage_call = 'printf \'%s\\n\' "$ios_certificate_password" |'
workflow_cases = [
  ["linux workflows accepted", release, mobile, true],
  ["iOS stager bypass refused", release, mobile.sub(stage_call, 'printf \'%s\\n\' "$ios_certificate_password" >/dev/null; cat /dev/null |'), false],
  ["rcodesign password argv refused", release,
   mobile.sub("--team \"$TEAM_ID\" --signing-identity", "--team \"$TEAM_ID\" --p12-password \"$x\" --signing-identity"), false],
  ["openssl pass argv refused", release.sub("openssl base64 -d -A -out \"$certificate_path\"",
   "openssl base64 -d -A -out \"$certificate_path\"; openssl pkcs12 -passin pass:fixture"), mobile, false],
]
Dir.mktmpdir("passvault-signing-workflows.") do |temporary|
  release_path = File.join(temporary, "release.yml")
  mobile_path = File.join(temporary, "mobile.yml")
  workflow_cases.each do |name, release_source, mobile_source, expected|
    if !expected && release_source == release && mobile_source == mobile
      abort("Fixture mutation not applied: #{name}")
    end
    File.write(release_path, release_source)
    File.write(mobile_path, mobile_source)
    stdout, stderr, status = Open3.capture3(
      RbConfig.ruby, File.join(__dir__, "validate-apple-signing-secret-boundary.rb"),
      release_path, mobile_path, File.join(__dir__, "import-apple-signing-certificate.sh"),
      File.join(__dir__, "verify-ios-release-signing.sh"), File.join(__dir__, "import-apple-key-from-stdin.py"),
    )
    abort("FAIL #{name}: #{stdout}#{stderr}") unless status.success? == expected
    puts "PASS #{name}"
  end
end
puts "#{cases.length + workflow_cases.length} static Apple signing boundary cases passed; temporary fixtures removed."
