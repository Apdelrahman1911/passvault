#!/usr/bin/env ruby

require "yaml"

release_path = File.expand_path(ARGV.fetch(0, ".github/workflows/release.yml"))
mobile_path = File.expand_path(ARGV.fetch(1, ".github/workflows/mobile-store-release.yml"))
importer_path = File.expand_path(
  ARGV.fetch(2, "scripts/import-apple-signing-certificate.sh"),
)
ios_verifier_path = File.expand_path(ARGV.fetch(3, "scripts/verify-ios-release-signing.sh"))
key_importer_path = File.expand_path(ARGV.fetch(4, "scripts/import-apple-key-from-stdin.py"))
stager_path = File.expand_path(ARGV.fetch(5, "scripts/apple-linux/stage-apple-signing-identity.sh"))

def workflow(path)
  document = YAML.safe_load(File.read(path, encoding: "UTF-8"), aliases: true)
  abort("#{path} must contain a jobs mapping") unless document.is_a?(Hash) && document["jobs"].is_a?(Hash)
  document
end

def shell_commands(document)
  commands = document.fetch("jobs").values.flat_map do |job|
    Array(job["steps"]).each_with_object([]) do |step, result|
      result << step["run"] if step["run"]
    end
  end
  commands.map { |source| source.gsub(/\\\r?\n[ \t]*/, " ") }
end

release = workflow(release_path)
mobile = workflow(mobile_path)
all_commands = shell_commands(release) + shell_commands(mobile)
ios_verifier_source = File.read(ios_verifier_path, encoding: "UTF-8").gsub(/\\\r?\n[ \t]*/, " ")
all_commands << ios_verifier_source

all_commands.each do |source|
  source.each_line do |line|
    if line.match?(/\bsecurity\s+import\b.*(?:^|\s)-P(?:\s|=)/)
      abort("Apple certificate import must not receive a password argument")
    end
    if line.match?(/\bnotarytool\s+store-credentials\b.*(?:^|\s)--password(?:\s|=)/)
      abort("notarytool must not receive a password argument")
    end
  end
end

release_source = File.read(release_path, encoding: "UTF-8")
%w[MACOS_NOTARIZATION_APPLE_ID MACOS_NOTARIZATION_PASSWORD].each do |legacy_name|
  abort("#{release_path} still references retired #{legacy_name}") if release_source.include?(legacy_name)
end

expected_secret_env = {
  "MACOS_CERTIFICATE_BASE64" => "${{ secrets.MACOS_CERTIFICATE_BASE64 }}",
  "MACOS_CERTIFICATE_PASSWORD" => "${{ secrets.MACOS_CERTIFICATE_PASSWORD }}",
  "ASC_PRIVATE_KEY_BASE64" => "${{ secrets.ASC_PRIVATE_KEY_BASE64 }}",
}

def require_runner_guard(steps, guard_name, stage_name, job)
  guard_index = steps.index { |step| step["name"] == guard_name }
  stage_index = steps.index { |step| step["name"] == stage_name }
  abort("The #{job} signing job is missing its runner guard or identity staging step") unless guard_index && stage_index
  abort("The #{job} runner guard must execute before signing secrets are materialized") unless guard_index < stage_index
  guard_run = steps.fetch(guard_index).fetch("run", "")
  unless guard_run.include?("RUNNER_ENVIRONMENT") && guard_run.include?("github-hosted") &&
         guard_run.include?("exit 1")
    abort("The #{job} signing runner guard must fail closed outside GitHub-hosted runners")
  end
  secret_steps = steps.each_index.select do |index|
    steps.fetch(index).fetch("env", {}).values.any? { |value| value.to_s.include?("secrets.") }
  end
  if secret_steps.any? { |index| index < guard_index }
    abort("The #{job} job materializes secrets before its runner guard")
  end
  steps.fetch(stage_index)
end

# Linux-hosted signing (docs/APPLE_ON_LINUX_CI.md): rcodesign reads a 0600 PKCS#12 staged by
# scripts/apple-linux/stage-apple-signing-identity.sh, which receives the password on stdin
# and hands it to OpenSSL over a file descriptor. Passwords never reach argv.
macos_steps = release.fetch("jobs").fetch("build-desktop-macos").fetch("steps")
stage_step = require_runner_guard(
  macos_steps, "Require isolated GitHub-hosted runner", "Stage macOS signing identity and notary key", "macOS",
)
expected_secret_env.each do |name, expression|
  abort("The macOS identity staging step is missing #{name}") unless stage_step.dig("env", name) == expression
end
stage_run = stage_step.fetch("run", "")
[
  "scripts/apple-linux/stage-apple-signing-identity.sh",
  "rcodesign encode-app-store-connect-api-key",
].each do |fragment|
  abort("The macOS identity staging step is missing #{fragment}") unless stage_run.include?(fragment)
end
unless stage_run.match?(/printf '%s\\n' "\$certificate_password" \|\s*scripts\/apple-linux\/stage-apple-signing-identity\.sh/)
  abort("The macOS certificate password must reach the identity stager on standard input")
end

ios_steps = mobile.fetch("jobs").fetch("ios").fetch("steps")
ios_stage = require_runner_guard(
  ios_steps, "Require isolated GitHub-hosted runner", "Create private runtime inputs and signing identity", "iOS",
)
ios_stage_run = ios_stage.fetch("run", "")
unless ios_stage_run.match?(/printf '%s\\n' "\$ios_certificate_password" \|\s*scripts\/apple-linux\/stage-apple-signing-identity\.sh/)
  abort("The iOS signing workflow bypasses the stdin-only Apple identity stager")
end

all_commands.each do |source|
  if source.match?(/-pass(?:in|out)\s+pass:/) || source.match?(/--p12-password(?:\s|=)/)
    abort("Apple signing passwords must not be passed as command arguments")
  end
end

stager = File.read(stager_path, encoding: "UTF-8")
unless stager.include?("-passin fd:3") && !stager.match?(/-pass(?:in|out)\s+pass:/)
  abort("The Apple identity stager must stream its password over a file descriptor")
end

# The local Mac verifier (scripts/verify-ios-release-signing.sh) still imports into a
# temporary keychain; keep that path argv-safe.
unless ios_verifier_source.include?("scripts/import-apple-signing-certificate.sh")
  abort("The local iOS signing verifier bypasses the argv-safe certificate importer")
end

importer = File.read(importer_path, encoding: "UTF-8")
import_commands = importer.gsub(/\\\r?\n[ \t]*/, " ").gsub(/\s+/, " ")
unless importer.include?('-passin fd:3') && import_commands.include?(
  '"$openssl_binary" pkey -traditional 2>/dev/null | bash "$repository_root/scripts/ci-python.sh" ' \
  '"$repository_root/scripts/import-apple-key-from-stdin.py" "$keychain_path" >/dev/null',
)
  abort("The certificate importer must stream its password and key through the buffered helper")
end

# Follow the private-key boundary into the helper rather than requiring the old
# live-pipe command in the shell importer. Pin the complete argument vector: no
# password argument, extractable key, or additional trusted application allowed.
key_importer = File.read(key_importer_path, encoding: "UTF-8")
expected_arguments = '["/usr/bin/security","import","/dev/stdin","-k",keychain,' \
  '"-t","priv","-f","openssl","-x","-T","/usr/bin/codesign","-T","/usr/bin/security",]'
arguments = key_importer[/subprocess\.run\(\s*(\[.*?\])\s*,\s*stdin=reader\s*,/m, 1]
unless arguments && arguments.gsub(/\s+/, "") == expected_arguments
  abort("The buffered key importer must use the fixed stdin-only non-extractable import command")
end

if importer.match?(/\bsecurity\s+import\b.*(?:^|\s)-P(?:\s|=)/)
  abort("The certificate importer contains a password argument")
end

puts "Apple signing secrets are absent from security/notarytool/rcodesign/OpenSSL arguments."
