package com.duoc.gestor_biblioteca.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

class OracleWalletBootstrapTest {

	private static final OracleWalletBootstrap.WalletDownloader NO_DEBE_DESCARGAR =
			(bucket, key, region) -> fail("No deberia intentar descargar el wallet");

	@TempDir
	Path tempDirectory;

	// ---------- extractWallet: lectura segura del ZIP ----------

	@Test
	void extractsWalletWithRootLevelTnsNames() throws IOException {
		Path stagingDirectory = Files.createDirectory(tempDirectory.resolve("staging"));

		OracleWalletBootstrap.extractWallet(walletArchive(Map.of(
				"tnsnames.ora", "wallet connection",
				"cwallet.sso", "wallet credential")), stagingDirectory);

		assertEquals("wallet connection", Files.readString(stagingDirectory.resolve("tnsnames.ora")));
		assertEquals("wallet credential", Files.readString(stagingDirectory.resolve("cwallet.sso")));
	}

	@Test
	void extractsDirectoriesAndNestedFiles() throws IOException {
		Path stagingDirectory = Files.createDirectory(tempDirectory.resolve("staging"));
		Map<String, String> entries = new LinkedHashMap<>();
		entries.put("tnsnames.ora", "wallet connection");
		entries.put("extra/", null);
		entries.put("extra/ojdbc.properties", "propiedades");

		OracleWalletBootstrap.extractWallet(walletArchive(entries), stagingDirectory);

		assertTrue(Files.isDirectory(stagingDirectory.resolve("extra")));
		assertEquals("propiedades", Files.readString(stagingDirectory.resolve("extra/ojdbc.properties")));
	}

	@Test
	void rejectsArchiveWithPathTraversal() throws IOException {
		Path stagingDirectory = Files.createDirectory(tempDirectory.resolve("staging"));
		InputStream archive = walletArchive(Map.of(
				"tnsnames.ora", "wallet connection",
				"../escaped.txt", "outside"));

		assertThrows(IOException.class, () -> OracleWalletBootstrap.extractWallet(archive, stagingDirectory));
		assertFalse(Files.exists(tempDirectory.resolve("escaped.txt")));
	}

	@Test
	void rejectsAbsolutePathsAndBackslashes() throws IOException {
		Path stagingDirectory = Files.createDirectory(tempDirectory.resolve("staging"));
		InputStream absoluto = walletArchive(Map.of("/etc/tnsnames.ora", "x"));
		InputStream barraInvertida = walletArchive(Map.of("..\\tnsnames.ora", "x"));

		assertThrows(IOException.class, () -> OracleWalletBootstrap.extractWallet(absoluto, stagingDirectory));
		assertThrows(IOException.class, () -> OracleWalletBootstrap.extractWallet(barraInvertida, stagingDirectory));
	}

	@Test
	void rejectsDuplicatePathsAfterNormalizing() throws IOException {
		Path stagingDirectory = Files.createDirectory(tempDirectory.resolve("staging"));
		Map<String, String> entries = new LinkedHashMap<>();
		entries.put("tnsnames.ora", "original");
		entries.put("otra/../tnsnames.ora", "reemplazo");
		InputStream archive = walletArchive(entries);

		assertThrows(IOException.class, () -> OracleWalletBootstrap.extractWallet(archive, stagingDirectory));
	}

	@Test
	void rejectsArchiveWithoutRootLevelTnsNames() throws IOException {
		Path stagingDirectory = Files.createDirectory(tempDirectory.resolve("staging"));
		InputStream anidado = walletArchive(Map.of("nested/tnsnames.ora", "wallet connection"));
		InputStream comoDirectorio = walletArchive(Map.of("tnsnames.ora/", ""));

		assertThrows(IOException.class, () -> OracleWalletBootstrap.extractWallet(anidado, stagingDirectory));
		assertThrows(IOException.class, () -> OracleWalletBootstrap.extractWallet(comoDirectorio, stagingDirectory));
	}

	// ---------- loadFromEnvironment: configuracion por variables de entorno ----------

	@Test
	void withoutBucketNorKeyDoesNothing() {
		OracleWalletBootstrap.loadFromEnvironment(entorno(Map.of()), NO_DEBE_DESCARGAR);
		OracleWalletBootstrap.loadFromEnvironment(
				entorno(Map.of("ORACLE_WALLET_S3_BUCKET", " ", "ORACLE_WALLET_S3_KEY", "")), NO_DEBE_DESCARGAR);
	}

	@Test
	void theDefaultEntryPointDoesNothingWithoutWalletVariables() {
		// Usa el entorno real del proceso: solo tiene sentido si no hay un wallet configurado
		assumeTrue(System.getenv("ORACLE_WALLET_S3_BUCKET") == null
				&& System.getenv("ORACLE_WALLET_S3_KEY") == null);
		assertDoesNotThrow(() -> OracleWalletBootstrap.loadFromEnvironment());
	}

	@Test
	void requiresBucketAndKeyTogether() {
		UnaryOperator<String> soloBucket = entorno(Map.of("ORACLE_WALLET_S3_BUCKET", "bucket"));
		UnaryOperator<String> soloKey = entorno(Map.of("ORACLE_WALLET_S3_KEY", "wallet.zip"));

		assertThrows(IllegalStateException.class,
				() -> OracleWalletBootstrap.loadFromEnvironment(soloBucket, NO_DEBE_DESCARGAR));
		assertThrows(IllegalStateException.class,
				() -> OracleWalletBootstrap.loadFromEnvironment(soloKey, NO_DEBE_DESCARGAR));
	}

	@Test
	void requiresAnAwsRegion() {
		UnaryOperator<String> sinRegion = entorno(Map.of(
				"ORACLE_WALLET_S3_BUCKET", "bucket", "ORACLE_WALLET_S3_KEY", "wallet.zip", "AWS_REGION", " "));

		IllegalStateException error = assertThrows(IllegalStateException.class,
				() -> OracleWalletBootstrap.loadFromEnvironment(sinRegion, NO_DEBE_DESCARGAR));
		assertTrue(error.getMessage().contains("AWS_REGION"));
	}

	@Test
	void downloadsTheWalletIntoTnsAdminAndCleansTheStagingDirectory() throws IOException {
		Path walletDirectory = tempDirectory.resolve("wallet");
		AtomicReference<String> descargado = new AtomicReference<>();
		byte[] zip = walletBytes(Map.of("tnsnames.ora", "wallet connection", "cwallet.sso", "credential"));

		OracleWalletBootstrap.loadFromEnvironment(entorno(Map.of(
				"ORACLE_WALLET_S3_BUCKET", "mi-bucket",
				"ORACLE_WALLET_S3_KEY", "wallet.zip",
				"AWS_REGION", "us-east-1",
				"TNS_ADMIN", walletDirectory.toString())),
				(bucket, key, region) -> {
					descargado.set(bucket + "/" + key + "@" + region.id());
					return new ByteArrayInputStream(zip);
				});

		assertEquals("mi-bucket/wallet.zip@us-east-1", descargado.get());
		assertEquals("wallet connection", Files.readString(walletDirectory.resolve("tnsnames.ora")));
		assertEquals("credential", Files.readString(walletDirectory.resolve("cwallet.sso")));
		assertFalse(quedoStaging(walletDirectory), "El directorio temporal de staging debe borrarse");
	}

	@Test
	void usesAwsDefaultRegionWhenAwsRegionIsMissing() throws IOException {
		Path walletDirectory = tempDirectory.resolve("wallet");
		AtomicReference<Region> regionUsada = new AtomicReference<>();
		byte[] zip = walletBytes(Map.of("tnsnames.ora", "wallet connection"));

		OracleWalletBootstrap.loadFromEnvironment(entorno(Map.of(
				"ORACLE_WALLET_S3_BUCKET", "bucket",
				"ORACLE_WALLET_S3_KEY", "wallet.zip",
				"AWS_DEFAULT_REGION", "us-west-2",
				"TNS_ADMIN", walletDirectory.toString())),
				(bucket, key, region) -> {
					regionUsada.set(region);
					return new ByteArrayInputStream(zip);
				});

		assertEquals(Region.US_WEST_2, regionUsada.get());
	}

	// ---------- loadWallet: errores de descarga o de contenido ----------

	@Test
	void wrapsDownloadErrorsAndLeavesNoStagingBehind() {
		Path walletDirectory = tempDirectory.resolve("wallet");

		IllegalStateException error = assertThrows(IllegalStateException.class,
				() -> OracleWalletBootstrap.loadWallet("bucket", "wallet.zip", Region.US_EAST_1, walletDirectory,
						(bucket, key, region) -> {
							throw new IOException("sin conexion");
						}));

		assertInstanceOf(IOException.class, error.getCause());
		assertFalse(quedoStaging(walletDirectory));
	}

	@Test
	void wrapsS3Errors() {
		Path walletDirectory = tempDirectory.resolve("wallet");
		S3Exception accesoDenegado = (S3Exception) S3Exception.builder().message("Access Denied").build();

		IllegalStateException error = assertThrows(IllegalStateException.class,
				() -> OracleWalletBootstrap.loadWallet("bucket", "wallet.zip", Region.US_EAST_1, walletDirectory,
						(bucket, key, region) -> {
							throw accesoDenegado;
						}));

		assertInstanceOf(S3Exception.class, error.getCause());
	}

	@Test
	void anInvalidWalletDoesNotReplaceTheCurrentFiles() throws IOException {
		Path walletDirectory = Files.createDirectory(tempDirectory.resolve("wallet"));
		Files.writeString(walletDirectory.resolve("tnsnames.ora"), "wallet vigente");
		byte[] sinTnsNames = walletBytes(Map.of("cwallet.sso", "credential"));

		assertThrows(IllegalStateException.class,
				() -> OracleWalletBootstrap.loadWallet("bucket", "wallet.zip", Region.US_EAST_1, walletDirectory,
						(bucket, key, region) -> new ByteArrayInputStream(sinTnsNames)));

		assertEquals("wallet vigente", Files.readString(walletDirectory.resolve("tnsnames.ora")));
		assertFalse(Files.exists(walletDirectory.resolve("cwallet.sso")));
		assertFalse(quedoStaging(walletDirectory));
	}

	@Test
	void buildsS3ClientWithTheDefaultRuntimeConfiguration() {
		try (S3Client ignored = S3Client.builder().region(Region.US_EAST_1).build()) {
			assertNotNull(ignored);
		}
	}

	@Test
	void downloadFromS3ReadsTheObjectAndClosesTheClient() throws IOException {
		byte[] contenido = walletBytes(Map.of("tnsnames.ora", "db_high = (...)"));
		S3Client s3 = mock(S3Client.class);
		S3ClientBuilder builder = mock(S3ClientBuilder.class);
		when(builder.region(Region.SA_EAST_1)).thenReturn(builder);
		when(builder.build()).thenReturn(s3);
		when(s3.getObject(any(GetObjectRequest.class))).thenReturn(new ResponseInputStream<>(
				GetObjectResponse.builder().build(), AbortableInputStream.create(new ByteArrayInputStream(contenido))));

		// Reemplaza S3Client.builder() solo dentro de este bloque: no hay red ni credenciales
		try (MockedStatic<S3Client> s3Estatico = mockStatic(S3Client.class)) {
			s3Estatico.when(S3Client::builder).thenReturn(builder);
			try (InputStream descargado = OracleWalletBootstrap.downloadFromS3("mi-bucket", "wallet/Wallet.zip", Region.SA_EAST_1)) {
				assertArrayEquals(contenido, descargado.readAllBytes());
			}
		}

		ArgumentCaptor<GetObjectRequest> pedido = ArgumentCaptor.forClass(GetObjectRequest.class);
		verify(s3).getObject(pedido.capture());
		assertEquals("mi-bucket", pedido.getValue().bucket());
		assertEquals("wallet/Wallet.zip", pedido.getValue().key());
		verify(s3).close();
	}

	// ---------- utilidades ----------

	private static UnaryOperator<String> entorno(Map<String, String> variables) {
		Map<String, String> copia = new HashMap<>(variables);
		return copia::get;
	}

	private static boolean quedoStaging(Path walletDirectory) {
		if (!Files.exists(walletDirectory)) {
			return false;
		}
		try (Stream<Path> archivos = Files.list(walletDirectory)) {
			return archivos.anyMatch(path -> path.getFileName().toString().startsWith(".staging-"));
		}
		catch (IOException exception) {
			throw new IllegalStateException(exception);
		}
	}

	private ByteArrayInputStream walletArchive(Map<String, String> entries) throws IOException {
		return new ByteArrayInputStream(walletBytes(entries));
	}

	/** Arma un ZIP en memoria; una entrada terminada en "/" con valor null es un directorio. */
	private static byte[] walletBytes(Map<String, String> entries) throws IOException {
		ByteArrayOutputStream archive = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(archive)) {
			for (Map.Entry<String, String> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				if (entry.getValue() != null) {
					zip.write(entry.getValue().getBytes());
				}
				zip.closeEntry();
			}
		}
		return archive.toByteArray();
	}

}
