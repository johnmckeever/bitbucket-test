package com.datamigrators.mettle.command;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.beust.jcommander.IParametersValidator;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import com.beust.jcommander.ParametersDelegate;
import com.datamigrators.mettle.command.annotations.Command;
import com.datamigrators.mettle.command.api.RunnableCommand;
import com.datamigrators.mettle.command.utils.Cp4dConnection;
import com.datamigrators.mettle.command.utils.Cp4dCredentials;
import com.datamigrators.mettle.command.utils.ProjectRef;
import com.datamigrators.mettle.exception.ReadAssetRepositoryException;
import com.datamigrators.mettle.nextgen.deploy.AssetTypeNotSupportedException;
import com.datamigrators.mettle.nextgen.deploy.ChangeDetectionService;
import com.datamigrators.mettle.nextgen.deploy.DeletionService;
import com.datamigrators.mettle.nextgen.deploy.DeletionService.AssetDeletionResult;
import com.datamigrators.mettle.nextgen.deploy.ImpactAnalysisService;
import com.datamigrators.mettle.nextgen.deploy.ImportService;
import com.datamigrators.mettle.nextgen.deploy.api.AssetMetadata;
import com.datamigrators.mettle.nextgen.deploy.api.ProjectTrackingStatusResponse;
import com.datamigrators.mettle.nextgen.migration.AssetImportResult;
import com.datamigrators.mettle.nextgen.migration.ImportResults;
import com.datamigrators.mettle.nextgen.repository.Asset;
import com.datamigrators.mettle.nextgen.repository.Cp4dAssetReference;
import com.datamigrators.mettle.nextgen.repository.Cp4dFingerprintComparison;
import com.datamigrators.mettle.nextgen.repository.datastage.DataStageExport;
import com.datamigrators.mettle.nextgen.repository.query.QueryBuilder;
import com.datamigrators.mettle.nextgen.utils.RequestReplyService;
import com.datamigrators.nextgen.client.authentication.Authenticator;
import com.datamigrators.nextgen.client.model.ds.migration.DataImportError;
import com.datamigrators.nextgen.client.model.ds.migration.DataImportStatus;
import com.datamigrators.nextgen.client.model.ds.migration.ImportFlowWarning;
import com.fasterxml.jackson.databind.ObjectMapper;

import retrofit2.Response;

import com.datamigrators.nextgen.client.ClientFactory;
import com.datamigrators.nextgen.client.api.ds.migration.MigrationApi;
import com.datamigrators.nextgen.client.api.ds.migration.MigrationApi.ProjectTrackingStatusBuilder;

@Command(name = "import", namespace = "datastage", description = "Incrementally import DataStage assets into a CP4D project")
public class DatastageImportCommand implements RunnableCommand {

    @ParametersDelegate
	private Cp4dCredentials credentials = new Cp4dCredentials();

	@ParametersDelegate
	private ProjectRef projectRef = new ProjectRef();

    @Parameter(names = "-assets", description = "Path to DataStage export zip file or directory", required = true)
    protected String assetsPath;

    @Parameter(names = "-include-job-in-test-name", description = "Test case names will include the job name in the jUnit reports", required = false)
    protected Boolean includeJobInTestName = false;

    private String projectId;
    private ClientFactory clientFactory;
    private Authenticator authenticator;
    private MigrationApi migrationClient;

    private PrintStream out;
    private PrintStream err;

	private final Logger logger = LoggerFactory.getLogger(DatastageImportCommand.class);

    @Override
    public void execute(PrintStream out, PrintStream err) throws KeyManagementException, NoSuchAlgorithmException, IOException, ReadAssetRepositoryException, URISyntaxException, AssetTypeNotSupportedException {

        this.out = out;
        this.err = err;

        try (Cp4dConnection connection = credentials.connect()) {

            projectId = projectRef.getProjectId(connection);
            clientFactory = connection.getFactory();
            authenticator = connection.getAuthenticator();

            migrationClient = connection.getFactory().createClient(MigrationApi.class, authenticator);

            DataStageExport export = new DataStageExport(Paths.get(assetsPath));

            Cp4dFingerprintComparison comparison = calculateProjectDifferences(export);

            if (!comparison.getRemoved().isEmpty()) {
                deleteAssets(comparison.getRemoved());
            }

            Collection<Asset> assetsToImport = getAssetsToImport(export, comparison);
            Collection<String> idsToImport = getIdsToImport(assetsToImport);

            out.println("\nMarking impacted assets for compilation");

            ImpactAnalysisService impactAnalysisService = new ImpactAnalysisService(clientFactory, authenticator, projectId);
            Collection<String> impactedAssets = impactAnalysisService.runImpactAnalysis(idsToImport);

            impactAnalysisService.markAssetsAsStale(impactedAssets);

            out.println("\nImporting added and modified assets...");

           importAssets(assetsToImport);

            out.println("\nDone.");

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("\nFailed due to thread interrupt. Assets may have still been imported.");
        } finally {
            if (clientFactory != null)
                clientFactory.shutdownNow();
        }
    }

    private Cp4dFingerprintComparison calculateProjectDifferences(DataStageExport export) throws IOException, AssetTypeNotSupportedException {

        ChangeDetectionService changeDetectionService = new ChangeDetectionService(migrationClient, projectId);
        Cp4dFingerprintComparison comparison = changeDetectionService.calculateFingerprintComparison(export);

        return comparison;
    }

    public Collection<Asset> getAssetsToImport(DataStageExport export, Cp4dFingerprintComparison comparison) {

        Collection<Cp4dAssetReference> refsToImport = new HashSet<>();
        refsToImport.addAll(comparison.getAdded());
        refsToImport.addAll(comparison.getModified());

        Collection<Asset> assetsToImport = new HashSet<>();

        for (Cp4dAssetReference ref : refsToImport) {
            Optional<Asset> asset = export.findFirstAsset(
                ref.getType(),
                QueryBuilder.assetField(Asset::getName).matchesPhrase(ref.getName()).build()
            );
            if (asset.isPresent()) {
                assetsToImport.add(asset.get());
            }
        }

        return assetsToImport;
    }

    private Collection<String> getIdsToImport(Collection<Asset> assetsToImport) throws IOException {

        ObjectMapper objectMapper = new ObjectMapper();

        ProjectTrackingStatusBuilder request = migrationClient.projectTrackingStatus()
            .withProjectId(projectId);

        Response<String> response = request.call();
        ProjectTrackingStatusResponse parsedResponse = objectMapper.readValue(response.body(), ProjectTrackingStatusResponse.class);

        Collection<AssetMetadata> assetMetadata = parsedResponse.getAllAssets();

        Map<String, String> nameTypeToId = new HashMap<>();

        for (AssetMetadata asset : assetMetadata) {
            nameTypeToId.put(String.format("%s.%s", asset.getName(), asset.getAssetType()), asset.getId());
        }

        Collection<String> idsToImport = new ArrayList<>();

        for (Asset asset : assetsToImport) {
            String id = nameTypeToId.get(String.format("%s.%s",
                asset.getName(),
                asset.getAssetType()
            ));
            if (id != null) idsToImport.add(id);
        }

        return idsToImport;
    }

    private ImportResults importAssets(Collection<Asset> assets) throws IOException, InterruptedException {

        RequestReplyService<Collection<Asset>, AssetImportResult, IOException> requestReplyService = constructRequestReplyService();
        requestReplyService.submit(assets);

        ImportResults importResults = new ImportResults();

        AssetImportResult importResult = requestReplyService.take();
        while (importResult != null) {

            importResults.add(importResult);
            handleImportResult(importResult);

            importResult = requestReplyService.take();
        }

        reportImportSummary(importResults);
        return importResults;
    }

    private RequestReplyService<Collection<Asset>, AssetImportResult, IOException> constructRequestReplyService() throws IOException {

        Path tmpDir = Files.createTempDirectory("MCI_DataStageImportCommand");

        RequestReplyService<Collection<Asset>, AssetImportResult, IOException> service = new ImportService.Builder()
            .withMigrationClient(migrationClient)
            .withProjectId(projectId)
            .withTmpDir(tmpDir)
            .build();

        return service;
    }

    private void deleteAssets(Collection<Cp4dAssetReference> assetsToDelete) {

        out.println("\nDeleting assets ...");
        out.println("(assets that exist in project but not in provided export)");

        DeletionService deletionService = new DeletionService(clientFactory, authenticator, projectId);
        Collection<AssetDeletionResult> deletionResults = deletionService.deleteAssets(assetsToDelete);

        for (AssetDeletionResult deletionResult : deletionResults) {

            String assetName = deletionResult.getAssetName();
            String assetType = deletionResult.getAssetType();

            if (deletionResult.isSuccess()) {
                out.println(String.format(" * Deleted: %s (%s)", assetName, assetType));
            } else {
                err.println(String.format(" * FAILED to delete: %s (%s)", assetName, assetType));
                logger.error("Failed to delete asset ", deletionResult.getException());
            }

        }
    }

    private void handleImportResult(AssetImportResult importResult) {

        String name = importResult.getName();
        String camsType = importResult.getCamsType();
        DataImportStatus status = importResult.getStatus();

        out.println(String.format(" * %s (%s): %s", name, camsType, status.getValue()));

        List<DataImportError> errors = importResult.getErrors();
        List<ImportFlowWarning> warnings = importResult.getWarnings();

        if (errors != null) {
            for (DataImportError error : errors) {
                err.println(String.format("\t ERROR - %s", error.getDescription()));
            }
        }

        // TODO: where should we log this? Probably a debug file
        if (warnings != null) {
            for (ImportFlowWarning warning : warnings) {
                err.println(String.format("\t WARNING - %s", warning.getDescription()));
            }
        }

    }

    private void reportImportSummary(ImportResults importResults) {

        if (importResults.getAll().isEmpty()) {
            out.println("Nothing imported");
            return;
        }

        Map<DataImportStatus, Integer> statusCount = new HashMap<>();

        for (AssetImportResult importResult : importResults.getAll()) {

            DataImportStatus status = importResult.getStatus();

            if (statusCount.containsKey(status)) {
                Integer count = statusCount.get(status);
                statusCount.put(status, ++count);
            } else {
                statusCount.put(status, 1);
            }

        }

        out.println("\nImport Summary:");

        for (DataImportStatus status : statusCount.keySet()) {
            out.println(String.format(" * %s: %d", status.getValue(), statusCount.get(status)));
        }

    }

    public static class AssetsFileOrDirectoryExists implements IParametersValidator {

        @Override
        public void validate(Map<String, Object> parameters) throws ParameterException {

            String assetsPath = parameters.get("-assets").toString();

            File export = new File(assetsPath);
            if (!export.isDirectory() && !export.isFile()) {
                throw new ParameterException("\n-assets parameter is not a valid file or directory\n");
            }

        }

    }

}