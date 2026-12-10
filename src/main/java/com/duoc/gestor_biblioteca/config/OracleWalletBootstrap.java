package com.duoc.gestor_biblioteca.config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

// Tomado del backend de ejemplo del profesor (cvalverd): en AWS descarga la wallet (ZIP) desde S3 a TNS_ADMIN al arrancar.
// Si ORACLE_WALLET_S3_BUCKET/KEY no estan definidas (local), no hace nada.
public final class OracleWalletBootstrap {

	private static final String BUCKET_ENV = "ORACLE_WALLET_S3_BUCKET";
	private static final String KEY_ENV = "ORACLE_WALLET_S3_KEY";

	private OracleWalletBootstrap() {
	}

	/** Descarga del ZIP del wallet; en produccion es S3, en los tests un ZIP en memoria. */
	@FunctionalInterface
	interface WalletDownloader {
		InputStream download(String bucket, String key, Region region) throws IOException;
	}

	public static void loadFromEnvironment() {
		loadFromEnvironment(System::getenv, OracleWalletBootstrap::downloadFromS3);
	}

	// Recibe las variables de entorno y la descarga como parametros para poder probarlo sin AWS
	static void loadFromEnvironment(UnaryOperator<String> environment, WalletDownloader downloader) {
		String bucket = environment.apply(BUCKET_ENV);
		String key = environment.apply(KEY_ENV);
		boolean hasBucket = bucket != null && !bucket.isBlank();
		boolean hasKey = key != null && !key.isBlank();

		if (!hasBucket && !hasKey) {
			return;
		}
		if (!hasBucket || !hasKey) {
			throw new IllegalStateException(BUCKET_ENV + " and " + KEY_ENV + " must both be configured.");
		}

		String region = environment.apply("AWS_REGION");
		if (region == null || region.isBlank()) {
			region = environment.apply("AWS_DEFAULT_REGION");
		}
		if (region == null || region.isBlank()) {
			throw new IllegalStateException("AWS_REGION must be configured to load the Oracle wallet from S3.");
		}

		String walletDirectory = environment.apply("TNS_ADMIN");
		if (walletDirectory == null || walletDirectory.isBlank()) {
			walletDirectory = "/app/wallet";
		}
		loadWallet(bucket, key, Region.of(region), Path.of(walletDirectory), downloader);
	}

	static void loadWallet(String bucket, String key, Region region, Path walletDirectory,
			WalletDownloader downloader) {
		Path stagingDirectory = null;
		try {
			// El staging va dentro del directorio del wallet (solo lo puede escribir el usuario de la app),
			// no en el /tmp compartido del sistema, donde otro proceso podria leer o reemplazar los archivos.
			Path walletRoot = Files.createDirectories(walletDirectory.toAbsolutePath().normalize());
			stagingDirectory = Files.createTempDirectory(walletRoot, ".staging-");
			try (InputStream archive = downloader.download(bucket, key, region)) {
				extractWallet(archive, stagingDirectory);
			}
			copyWalletFiles(stagingDirectory, walletRoot);
		}
		catch (IOException | S3Exception exception) {
			throw new IllegalStateException("Unable to load the Oracle wallet from S3.", exception);
		}
		finally {
			if (stagingDirectory != null) {
				deleteStagingDirectory(stagingDirectory);
			}
		}
	}

	// El wallet pesa pocos KB: se lee completo para poder cerrar el cliente de S3 de inmediato
	static InputStream downloadFromS3(String bucket, String key, Region region) throws IOException {
		try (S3Client s3 = S3Client.builder().region(region).build();
				ResponseInputStream<GetObjectResponse> object = s3.getObject(
						GetObjectRequest.builder().bucket(bucket).key(key).build())) {
			return new ByteArrayInputStream(object.readAllBytes());
		}
	}

	static void extractWallet(InputStream archive, Path stagingDirectory) throws IOException {
		Path root = stagingDirectory.toAbsolutePath().normalize();
		Set<Path> extractedPaths = new HashSet<>();
		boolean hasTnsNames = false;

		try (ZipInputStream zip = new ZipInputStream(archive)) {
			ZipEntry entry;
			while ((entry = zip.getNextEntry()) != null) {
				String entryName = entry.getName();
				if (entryName.isBlank() || entryName.startsWith("/") || entryName.contains("\\")) {
					throw new IOException("The Oracle wallet archive contains an unsafe path.");
				}

				Path relativePath = Path.of(entryName).normalize();
				Path destination = root.resolve(relativePath).normalize();
				if (relativePath.isAbsolute() || relativePath.startsWith("..") || !destination.startsWith(root)
						|| !extractedPaths.add(relativePath)) {
					throw new IOException("The Oracle wallet archive contains an unsafe or duplicate path.");
				}

				if (relativePath.equals(Path.of("tnsnames.ora")) && !entry.isDirectory()) {
					hasTnsNames = true;
				}
				if (entry.isDirectory()) {
					Files.createDirectories(destination);
				}
				else {
					Path parent = destination.getParent();
					if (parent != null) {
						Files.createDirectories(parent);
					}
					try (var output = Files.newOutputStream(destination)) {
						zip.transferTo(output);
					}
				}
				zip.closeEntry();
			}
		}

		if (!hasTnsNames) {
			throw new IOException("The Oracle wallet archive does not contain a root-level tnsnames.ora.");
		}
	}

	private static void copyWalletFiles(Path stagingDirectory, Path walletDirectory) throws IOException {
		Path destinationRoot = walletDirectory.toAbsolutePath().normalize();
		Files.createDirectories(destinationRoot);
		try (Stream<Path> paths = Files.walk(stagingDirectory)) {
			for (Path source : paths.toList()) {
				if (source.equals(stagingDirectory)) {
					continue;
				}
				Path destination = destinationRoot.resolve(stagingDirectory.relativize(source)).normalize();
				if (!destination.startsWith(destinationRoot)) {
					throw new IOException("The Oracle wallet archive contains an unsafe path.");
				}
				if (Files.isDirectory(source)) {
					Files.createDirectories(destination);
				}
				else {
					Path parent = destination.getParent();
					if (parent != null) {
						Files.createDirectories(parent);
					}
					Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
				}
			}
		}
	}

	private static void deleteStagingDirectory(Path directory) {
		try (Stream<Path> paths = Files.walk(directory)) {
			for (Path path : paths.sorted((left, right) -> right.compareTo(left)).toList()) {
				Files.deleteIfExists(path);
			}
		}
		catch (IOException exception) {
			throw new IllegalStateException("Unable to clean up temporary Oracle wallet files.", exception);
		}
	}

}
