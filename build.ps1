# 需要 zip/unzip
# $system32 = [System.Environment]::GetEnvironmentVariable("WINDIR") + "\System32"
# Invoke-WebRequest -Uri "http://stahlworks.com/dev/zip.exe" -OutFile "$system32\zip.exe"
# Invoke-WebRequest -Uri "http://stahlworks.com/dev/unzip.exe" -OutFile "$system32\unzip.exe"

$localPropertiesPath = Join-Path $PSScriptRoot "local.properties"
$gradleJavaArgs = @()
if (Test-Path $localPropertiesPath) {
    foreach ($rawLine in Get-Content -Path $localPropertiesPath -Encoding UTF8) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith("#") -or $line.StartsWith("!")) {
            continue
        }
        $idx = $line.IndexOf("=")
        if ($idx -le 0) { continue }
        $key = $line.Substring(0, $idx).Trim()
        if ($key -ieq "java.home" -or $key -ieq "JAVA_HOME") {
            $val = $line.Substring($idx + 1).Trim()
            if (($val.StartsWith('"') -and $val.EndsWith('"')) -or ($val.StartsWith("'") -and $val.EndsWith("'"))) {
                if ($val.Length -ge 2) { $val = $val.Substring(1, $val.Length - 2) }
            }
            $val = $val.Replace("\\", "\").Trim()
            if (-not [string]::IsNullOrWhiteSpace($val)) {
                if (-not (Test-Path $val -PathType Container)) {
                    throw "Configured java.home in local.properties does not exist: $val"
                }
                $env:JAVA_HOME = $val
                $env:PATH = "$(Join-Path $val 'bin');$env:PATH"
                $gradleJavaArgs = @("-Dorg.gradle.java.home=$val")
            }
            break
        }
    }
}

.\gradlew @gradleJavaArgs clean
.\gradlew @gradleJavaArgs :check-license
.\gradlew @gradleJavaArgs classes -x test
.\gradlew @gradleJavaArgs :jar :copy-dependencies :jlink
.\gradlew @gradleJavaArgs :jpackage
.\gradlew @gradleJavaArgs :dist
