require 'json'

package = JSON.parse(File.read(File.join(__dir__, 'package.json')))

Pod::Spec.new do |s|
  s.name = 'SeigetagNfc'
  s.version = package['version']
  s.summary = 'SeigeTag NDEF-only NFC Capacitor plugin'
  s.license = package['license'] || 'UNLICENSED'
  s.homepage = 'https://github.com/seigetag/seigetag'
  s.author = 'SeigeTag'
  s.source = { :git => 'https://github.com/seigetag/seigetag.git', :tag => s.version.to_s }
  s.source_files = 'ios/Sources/**/*.{swift,h,m,c,cc,mm,cpp}'
  s.ios.deployment_target = '15.0'
  s.dependency 'Capacitor'
  s.swift_version = '5.9'
end
