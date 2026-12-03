<#
.SYNOPSIS
    Starts FileSphere locally using the local-mysql-demo profile (MySQL 8 + AWS S3)
    without writing secrets to tracked files or passing credentials on CLI arguments.

.DESCRIPTION
    Compatible with Windows PowerShell 5.1+.
    Verifies the local MySQL service is running, securely prompts for DB_PASSWORD
    and JWT_SECRET without echoing input, sets process-scoped environment variables,
    launches FileSphere on port 18089, and clears temporary environment variables on exit.
#>
[CmdletBinding()]
param(
    [string]$MySqlServiceName = 'MySQL80',
    [int]$Port = 18089
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function ConvertFrom-SecureStringToPlainText {
    param(
        [Parameter(Mandatory = $true)]
        [System.Security.SecureString]$SecureValue
    )
    $bstr = [System.IntPtr]::Zero
    try {
        $bstr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($SecureValue)
        return [System.Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
    }
    finally {
        if ($bstr -ne [System.IntPtr]::Zero) {
            [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
        }
    }
}

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent $scriptDir
$jarPath = Join-Path $projectRoot 'target\filesphere-0.0.1-SNAPSHOT.jar'

# 1. Verify the local MySQL service exists and is running (never touches ./data or S3).
$mysqlService = Get-Service -Name $MySqlServiceName -ErrorAction SilentlyContinue
if ($null -eq $mysqlService) {
    $mysqlService = Get-Service -Name '*mysql*' -ErrorAction SilentlyContinue | Select-Object -First 1
}
if ($null -eq $mysqlService) {
    Write-Error "MySQL Windows service '$MySqlServiceName' was not found. Install/configure MySQL 8 and retry."
    exit 1
}
if ($mysqlService.Status -ne 'Running') {
    Write-Error "MySQL service '$($mysqlService.Name)' is currently '$($mysqlService.Status)'. Start the service (e.g. Start-Service $($mysqlService.Name)) before launching FileSphere."
    exit 1
}
Write-Host "Verified MySQL service '$($mysqlService.Name)' is Running." -ForegroundColor Green

# 2. Check packaged executable JAR availability.
if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) {
    Write-Host "Packaged JAR not found at '$jarPath'. Building with Maven (skipTests)..." -ForegroundColor Yellow
    Push-Location $projectRoot
    try {
        $mvnCmd = Get-Command 'mvn.cmd' -ErrorAction SilentlyContinue
        if ($null -eq $mvnCmd) {
            $mvnCmd = Get-Command 'mvn' -ErrorAction SilentlyContinue
        }
        if ($null -eq $mvnCmd) {
            Write-Error 'Maven executable not found in PATH. Run mvn -DskipTests package first.'
            exit 1
        }
        & $mvnCmd.Source -q -DskipTests package
        if ($LASTEXITCODE -ne 0) {
            Write-Error "Maven package failed with exit code $LASTEXITCODE."
            exit 1
        }
    }
    finally {
        Pop-Location
    }
}

# 3. Prompt securely for DB_PASSWORD and JWT_SECRET (process memory only, never echoed or passed on CLI).
$configuredDbUser = [System.Environment]::GetEnvironmentVariable('DB_USERNAME', 'Process')
$dbUser = if ([string]::IsNullOrWhiteSpace($configuredDbUser)) { 'filesphere_app' } else { $configuredDbUser }
$plainDbPassword = $null
$plainJwtSecret = $null
try {
    $secureDbPassword = Read-Host -Prompt "Enter MySQL password for user '$dbUser'" -AsSecureString
    $plainDbPassword = ConvertFrom-SecureStringToPlainText -SecureValue $secureDbPassword
    if ([string]::IsNullOrWhiteSpace($plainDbPassword)) {
        Write-Error 'DB_PASSWORD cannot be empty.'
        exit 1
    }

    $secureJwtSecret = Read-Host -Prompt 'Enter JWT_SECRET (minimum 32 UTF-8 characters)' -AsSecureString
    $plainJwtSecret = ConvertFrom-SecureStringToPlainText -SecureValue $secureJwtSecret
    if ([string]::IsNullOrWhiteSpace($plainJwtSecret) -or ([System.Text.Encoding]::UTF8.GetByteCount($plainJwtSecret) -lt 32)) {
        Write-Error 'JWT_SECRET must be at least 32 UTF-8 characters (bytes) for HS256 signing.'
        exit 1
    }
}
catch {
    $plainDbPassword = $null
    $plainJwtSecret = $null
    throw
}

$managedVars = @(
    'DB_URL',
    'DB_USERNAME',
    'DB_PASSWORD',
    'JWT_SECRET',
    'STORAGE_PROVIDER',
    'AWS_PROFILE',
    'AWS_REGION',
    'AWS_S3_BUCKET_NAME',
    'AWS_S3_MULTIPART_PART_SIZE_MB',
    'AWS_S3_MULTIPART_SESSION_EXPIRY_HOURS',
    'AWS_S3_PRESIGNED_EXPIRY_MINUTES',
    'AWS_S3_MULTIPART_CLEANUP_INTERVAL_MS',
    'AWS_S3_MULTIPART_RECOVERY_INTERVAL_MS',
    'APP_UPLOAD_FINALIZATION_STALE_SECONDS',
    'MAX_FILE_SIZE_MB',
    'MULTIPART_MAX_FILE_SIZE_BYTES',
    'MAX_CONCURRENT_SMALL_UPLOADS',
    'MAX_CONCURRENT_LARGE_UPLOADS'
)

$previousValues = @{}
foreach ($varName in $managedVars) {
    $previousValues[$varName] = [System.Environment]::GetEnvironmentVariable($varName, 'Process')
}

function Set-DefaultProcessEnvIfMissing {
    param(
        [Parameter(Mandatory = $true)][string]$Name,
        [Parameter(Mandatory = $true)][string]$DefaultValue
    )
    $current = [System.Environment]::GetEnvironmentVariable($Name, 'Process')
    if ([string]::IsNullOrWhiteSpace($current)) {
        [System.Environment]::SetEnvironmentVariable($Name, $DefaultValue, 'Process')
    }
}

$appExitCode = 0
Push-Location $projectRoot
try {
    $javaCmd = Get-Command 'java' -ErrorAction SilentlyContinue
    if ($null -eq $javaCmd) {
        Write-Error 'Java 17 runtime (java) was not found in PATH.'
        $appExitCode = 1
    }
    else {
        # Required process-scoped DB, JWT, and AWS S3 configuration
        [System.Environment]::SetEnvironmentVariable('DB_URL', 'jdbc:mysql://localhost:3306/filesphere_db?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC', 'Process')
        [System.Environment]::SetEnvironmentVariable('DB_USERNAME', $dbUser, 'Process')
        [System.Environment]::SetEnvironmentVariable('DB_PASSWORD', $plainDbPassword, 'Process')
        [System.Environment]::SetEnvironmentVariable('JWT_SECRET', $plainJwtSecret, 'Process')

        # Clear temporary plaintext copies now that process env holds them
        $plainDbPassword = $null
        $plainJwtSecret = $null

        [System.Environment]::SetEnvironmentVariable('STORAGE_PROVIDER', 's3', 'Process')
        [System.Environment]::SetEnvironmentVariable('AWS_PROFILE', 'filesphere-dev', 'Process')
        [System.Environment]::SetEnvironmentVariable('AWS_REGION', 'ap-south-1', 'Process')
        [System.Environment]::SetEnvironmentVariable('AWS_S3_BUCKET_NAME', 'filesphere-dev-thevibingteen-2026', 'Process')

        # Retain current multipart upload configuration (overrideable cleanly if already set in caller shell)
        Set-DefaultProcessEnvIfMissing -Name 'AWS_S3_MULTIPART_PART_SIZE_MB' -DefaultValue '16'
        Set-DefaultProcessEnvIfMissing -Name 'AWS_S3_MULTIPART_SESSION_EXPIRY_HOURS' -DefaultValue '48'
        Set-DefaultProcessEnvIfMissing -Name 'AWS_S3_PRESIGNED_EXPIRY_MINUTES' -DefaultValue '15'
        Set-DefaultProcessEnvIfMissing -Name 'AWS_S3_MULTIPART_CLEANUP_INTERVAL_MS' -DefaultValue '900000'
        Set-DefaultProcessEnvIfMissing -Name 'AWS_S3_MULTIPART_RECOVERY_INTERVAL_MS' -DefaultValue '30000'
        Set-DefaultProcessEnvIfMissing -Name 'APP_UPLOAD_FINALIZATION_STALE_SECONDS' -DefaultValue '120'
        Set-DefaultProcessEnvIfMissing -Name 'MAX_FILE_SIZE_MB' -DefaultValue '25'
        Set-DefaultProcessEnvIfMissing -Name 'MULTIPART_MAX_FILE_SIZE_BYTES' -DefaultValue '5368709120'
        Set-DefaultProcessEnvIfMissing -Name 'MAX_CONCURRENT_SMALL_UPLOADS' -DefaultValue '2'
        Set-DefaultProcessEnvIfMissing -Name 'MAX_CONCURRENT_LARGE_UPLOADS' -DefaultValue '1'

        Write-Host "Starting FileSphere (profile=local-mysql-demo, port=$Port, db=localhost:3306/filesphere_db, s3=filesphere-dev-thevibingteen-2026)..." -ForegroundColor Cyan

        # Never pass DB_PASSWORD, JWT_SECRET, or AWS secrets as JVM CLI arguments.
        & $javaCmd.Source -jar $jarPath '--spring.profiles.active=local-mysql-demo' "--server.port=$Port"
        $appExitCode = $LASTEXITCODE
    }
}
finally {
    Pop-Location
    $plainDbPassword = $null
    $plainJwtSecret = $null
    foreach ($varName in $managedVars) {
        $prev = $previousValues[$varName]
        [System.Environment]::SetEnvironmentVariable($varName, $prev, 'Process')
    }
    Write-Host 'Cleared temporary FileSphere process environment variables.' -ForegroundColor DarkGray
}
exit $appExitCode
