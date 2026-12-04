package com.filesphere.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies profile isolation, absence of hardcoded secrets or unsafe MySQL root defaults,
 * and compatibility across local-mysql-demo, local-demo (H2 fallback), test, and prod profiles.
 */
class ProfileConfigurationTest {

    @Test
    void baseApplicationProperties_neverDefaultsToRootOrEmptyPasswordOrStaticJwtSecret() throws Exception {
        Properties base = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));

        assertEquals("${DB_USERNAME}", base.getProperty("spring.datasource.username"));
        assertEquals("${DB_PASSWORD}", base.getProperty("spring.datasource.password"));
        assertEquals("${JWT_SECRET}", base.getProperty("jwt.secret"));
        assertEquals("com.mysql.cj.jdbc.Driver", base.getProperty("spring.datasource.driver-class-name"));
        assertEquals("org.hibernate.dialect.MySQLDialect", base.getProperty("spring.jpa.properties.hibernate.dialect"));
        assertEquals("${RANSOMWARE_DETECTION_ENABLED:true}", base.getProperty("app.security.ransomware.enabled"));
        assertEquals("${RANSOMWARE_MONITORING_WINDOW_SECONDS:300}", base.getProperty("app.security.ransomware.monitoring-window-seconds"));
        assertEquals("${RANSOMWARE_MASS_DELETION_THRESHOLD:8}", base.getProperty("app.security.ransomware.mass-deletion-threshold"));
        assertEquals("${RANSOMWARE_RAPID_MODIFICATION_THRESHOLD:10}", base.getProperty("app.security.ransomware.rapid-modification-threshold"));
        assertEquals("${RANSOMWARE_UPLOAD_COUNT_THRESHOLD:20}", base.getProperty("app.security.ransomware.upload-count-threshold"));
        assertEquals("${RANSOMWARE_UPLOAD_AGGREGATE_SIZE_BYTES:536870912}", base.getProperty("app.security.ransomware.upload-aggregate-size-bytes"));
        assertEquals("${RANSOMWARE_ALERT_THRESHOLD:25}", base.getProperty("app.security.ransomware.alert-threshold"));
        assertEquals("${PROTECTION_ENABLED:true}", base.getProperty("app.security.protection.enabled"));
        assertEquals("${PROTECTION_ACTIVATION_RISK_THRESHOLD:50}", base.getProperty("app.security.protection.activation-risk-threshold"));
        assertEquals("${PROTECTION_RESTRICT_NEW_FILE_UPLOAD:false}", base.getProperty("app.security.protection.restrict-new-file-upload"));
        assertEquals("${PROTECTION_REQUIRE_ALERT_REVIEW:true}", base.getProperty("app.security.protection.require-alert-review-before-release"));
        assertEquals("${RECOVERY_ENABLED:true}", base.getProperty("app.recovery.enabled"));
        assertEquals("${RECOVERY_TRUSTED_CHECKPOINT_MAX_RISK_SCORE:25}", base.getProperty("app.recovery.trusted-checkpoint-max-risk-score"));
        assertEquals("${RECOVERY_RETAIN_CHECKPOINTS_ON_PERMANENT_DELETE:true}", base.getProperty("app.recovery.retain-checkpoints-on-permanent-delete"));
        assertEquals("${RECOVERY_DEFAULT_RETENTION_DAYS:90}", base.getProperty("app.recovery.default-retention-days"));
        assertEquals("${RECOVERY_VERIFY_ON_UPLOAD_COMMIT:true}", base.getProperty("app.recovery.verify-on-upload-commit"));
        assertEquals("${RECOVERY_ENFORCE_FAIL_CLOSED_ON_CORRUPTED:true}", base.getProperty("app.recovery.enforce-fail-closed-on-corrupted"));
        assertEquals("${RECOVERY_VERIFY_BEFORE_DOWNLOAD_SERVE:true}", base.getProperty("app.recovery.verify-before-download-serve"));
        assertEquals("${RECOVERY_DOWNLOAD_STAGING_MAX_BYTES:268435456}", base.getProperty("app.recovery.download-staging-max-bytes"));
    }

    @Test
    void localMysqlDemoProfile_configuresLeastPrivilegeUserRequiredSecretsAndS3Defaults() throws Exception {
        Properties mysqlDemo = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application-local-mysql-demo.properties"));

        String jdbcUrl = mysqlDemo.getProperty("spring.datasource.url");
        assertNotNull(jdbcUrl);
        assertTrue(jdbcUrl.contains("jdbc:mysql://localhost:3306/filesphere_db"));
        assertEquals("${DB_USERNAME:filesphere_app}", mysqlDemo.getProperty("spring.datasource.username"));
        assertEquals("${DB_PASSWORD}", mysqlDemo.getProperty("spring.datasource.password"));
        assertEquals("com.mysql.cj.jdbc.Driver", mysqlDemo.getProperty("spring.datasource.driver-class-name"));
        assertEquals("org.hibernate.dialect.MySQLDialect", mysqlDemo.getProperty("spring.jpa.properties.hibernate.dialect"));
        assertEquals("${DDL_AUTO:update}", mysqlDemo.getProperty("spring.jpa.hibernate.ddl-auto"));
        assertEquals("false", mysqlDemo.getProperty("spring.jpa.show-sql"));
        assertEquals("false", mysqlDemo.getProperty("spring.jpa.properties.hibernate.format_sql"));
        assertEquals("${JWT_SECRET}", mysqlDemo.getProperty("jwt.secret"));
        assertEquals("${STORAGE_PROVIDER:s3}", mysqlDemo.getProperty("app.storage.provider"));
        assertEquals("${AWS_REGION:ap-south-1}", mysqlDemo.getProperty("aws.region"));
        assertEquals("${AWS_S3_MULTIPART_PART_SIZE_MB:16}", mysqlDemo.getProperty("aws.s3.multipart-part-size-mb"));
    }

    @Test
    void localDemoH2FallbackProfile_remainsIntactWithoutBreakingH2Configuration() throws Exception {
        Properties h2Demo = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application-local-demo.properties"));

        String url = h2Demo.getProperty("spring.datasource.url");
        assertNotNull(url);
        assertTrue(url.contains("jdbc:h2:file:./data/filesphere-demo"));
        assertEquals("org.h2.Driver", h2Demo.getProperty("spring.datasource.driver-class-name"));
        assertEquals("org.hibernate.dialect.H2Dialect", h2Demo.getProperty("spring.jpa.properties.hibernate.dialect"));
    }

    @Test
    void prodProfile_retainsValidationStrategyAndNeverAcquiresLocalDefaults() throws Exception {
        Properties prod = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application-prod.properties"));

        assertEquals("${DDL_AUTO:validate}", prod.getProperty("spring.jpa.hibernate.ddl-auto"));
        assertEquals("false", prod.getProperty("spring.jpa.show-sql"));
        assertEquals("${STORAGE_PROVIDER:s3}", prod.getProperty("app.storage.provider"));
        assertNull(prod.getProperty("spring.datasource.url"));
        assertNull(prod.getProperty("spring.datasource.username"));
        assertNull(prod.getProperty("spring.datasource.password"));
        assertNull(prod.getProperty("jwt.secret"));
    }

    @Test
    void trackedEnvExampleAndGitignore_containNoRealSecretsAndExcludeSecretFiles() throws Exception {
        String envExample = Files.readString(Path.of(".env.example"), StandardCharsets.UTF_8);
        assertTrue(envExample.contains("DB_USERNAME=filesphere_app"));
        assertTrue(envExample.contains("DB_PASSWORD=replace-with-"));
        assertTrue(envExample.contains("JWT_SECRET=replace-with-"));
        assertFalse(envExample.contains("AKIA"));

        String gitignore = Files.readString(Path.of(".gitignore"), StandardCharsets.UTF_8);
        assertTrue(gitignore.contains(".env"));
        assertTrue(gitignore.contains(".env.*"));
        assertTrue(gitignore.contains("!.env.example"));
        assertTrue(gitignore.contains("application-secrets.properties"));
        assertTrue(gitignore.contains("data/"));
    }

    @Test
    void awsIamPolicyTemplate_grantsLeastPrivilegeListBucketAndObjectVersionPermissions() throws Exception {
        String iamJson = Files.readString(Path.of("deploy/aws/iam-policy-filesphere-app.json"), StandardCharsets.UTF_8);
        assertTrue(iamJson.contains("\"s3:ListBucket\""));
        assertTrue(iamJson.contains("\"arn:aws:s3:::filesphere-dev-thevibingteen-2026\""));
        assertFalse(iamJson.contains("YOUR_BUCKET_NAME"), "The committed application policy must not retain a bucket placeholder.");
        assertTrue(iamJson.contains("\"s3:PutObject\""));
        assertTrue(iamJson.contains("\"s3:GetObject\""));
        assertTrue(iamJson.contains("\"s3:GetObjectVersion\""));
        assertTrue(iamJson.contains("\"s3:DeleteObject\""));
        assertTrue(iamJson.contains("\"s3:AbortMultipartUpload\""));
        assertTrue(iamJson.contains("\"s3:ListMultipartUploadParts\""));
    }
}
