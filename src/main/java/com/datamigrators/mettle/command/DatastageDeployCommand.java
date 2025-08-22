package com.datamigrators.mettle.command;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.file.Paths;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.beust.jcommander.IParametersValidator;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import com.beust.jcommander.Parameters;
import com.datamigrators.mettle.command.annotations.Command;
import com.datamigrators.mettle.command.api.RunnableCommand;
import com.datamigrators.mettle.command.api.validators.MutuallyExcludeProjectOrProjectId;
import com.datamigrators.mettle.exception.ReadAssetRepositoryException;
import com.datamigrators.mettle.nextgen.deploy.AssetTypeNotSupportedException;
import com.datamigrators.mettle.nextgen.deploy.ChangeDetectionService;
import com.datamigrators.mettle.nextgen.deploy.DeletionService;
import com.datamigrators.mettle.nextgen.deploy.DeletionService.AssetDeletionResult;
import com.datamigrators.mettle.nextgen.deploy.ImpactAnalysisService;
import com.datamigrators.mettle.nextgen.deploy.ImportService;
import com.datamigrators.mettle.nextgen.migration.AssetImportResult;
import com.datamigrators.mettle.nextgen.migration.ImportResults;
import com.datamigrators.mettle.nextgen.repository.Cp4dAssetReference;
import com.datamigrators.mettle.nextgen.repository.Cp4dFingerprintComparison;
import com.datamigrators.mettle.nextgen.repository.cams.Cp4dInstance;
import com.datamigrators.mettle.nextgen.repository.datastage.DataStageExport;
import com.datamigrators.nextgen.client.authentication.Authenticator;
import com.datamigrators.nextgen.client.model.ds.migration.DataImportError;
import com.datamigrators.nextgen.client.model.ds.migration.DataImportStatus;
import com.datamigrators.nextgen.client.model.ds.migration.ImportFlowWarning;
import com.datamigrators.nextgen.client.ClientFactory;
import com.datamigrators.nextgen.client.api.ds.migration.MigrationApi;

@Command(name = "deploy", namespace = "datastage", description = "Import DataStage assets into a CP4D project")
@Parameters(parametersValidators = { MutuallyExcludeProjectOrProjectId.class, DatastageDeployCommand.AssetsFileOrDirectoryExists.class })
public class DatastageDeployCommand implements RunnableCommand {

    @Parameter(names = "-project", description = "The name of the CP4D project to import into (required when -project-id not provided)", required = false)
    protected String projectName;

    @Parameter(names = "-project-id", description = "The ID of the CP4D project to import into (required when -project-name not provided)", required = false)
    protected String projectId;

    @Parameter(names = "-url", description = "The base URL of the CP4D instance", required = true)
    protected String baseUrl;

    @Parameter(names = "-assets", description = "Path to DataStage export zip file or directory", required = true)
    protected String assetsPath;

    @Parameter(names = "-user", description = "CP4D/CP4DaaS username", required = true)
    protected String username;

    @Parameter(names = "-api-key", description = "CP4D/CP4DaaS API key", required = true)
    protected String apiKey;

    @Parameter(names = "-include-job-in-test-name", description = "Test case names will include the job name in the jUnit reports", required = false)
    protected Boolean includeJobInTestName = false;

    private ClientFactory clientFactory;
    private Authenticator authenticator;
    private MigrationApi migrationClient;

    private PrintStream out;
    private PrintStream err;

	private final Logger logger = LoggerFactory.getLogger(DatastageDeployCommand.class);

    @Override
    public void execute(PrintStream out, PrintStream err) throws KeyManagementException, NoSuchAlgorithmException, IOException, ReadAssetRepositoryException, URISyntaxException, AssetTypeNotSupportedException {

        this.out = out;
        this.err = err;

        try {
            initialise();

            DataStageExport export = new DataStageExport(Paths.get(assetsPath));

            Cp4dFingerprintComparison comparison = calculateProjectDifferences(export);

            if (!comparison.getRemoved().isEmpty()) {
                deleteAssets(comparison.getRemoved());
            }

            Collection<Cp4dAssetReference> refsToImport = new HashSet<>();
            refsToImport.addAll(comparison.getAdded());
            refsToImport.addAll(comparison.getModified());

            out.println("\nImporting added and modified assets...");

            ImportService importService = new ImportService(migrationClient, projectId);
            ImportResults importResults = importService.importAssets(export, refsToImport, this::handleImportResult);

            reportImportSummary(importResults);

            Collection<String> importedIds = importResults.getSuccessful()
                .stream()
                .filter(r -> r.getStatus().equals(DataImportStatus.COMPLETED))
                .map(AssetImportResult::getId)
                .toList();

            out.println("Marking impacted assets for compilation");

            ImpactAnalysisService impactAnalysisService = new ImpactAnalysisService(clientFactory, authenticator, projectId);
            Collection<String> impactedAssets = impactAnalysisService.runImpactAnalysis(importedIds);

            impactAnalysisService.markAssetsAsStale(impactedAssets);

            out.println("\nDone.");

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("\nFailed due to thread interrupt. Assets may have still been imported.");
        } finally {
            if (clientFactory != null)
                clientFactory.shutdownNow();
        }
    }

    private void initialise() throws IOException, KeyManagementException, NoSuchAlgorithmException {

        out.println("Authenticating with CP4D...");

        clientFactory = new ClientFactory(baseUrl);
        authenticator = clientFactory.createAuthenticator(username, apiKey);

        migrationClient = clientFactory.createClient(MigrationApi.class, authenticator);

        if (projectId == null)
            projectId = getProjectId(projectName, clientFactory, authenticator);
    }

    private String getProjectId(String projectName, ClientFactory clientFactory, Authenticator authenticator) throws IOException {

        Cp4dInstance instance = new Cp4dInstance(clientFactory, authenticator);

        Map<String, String> projects = instance.getProjects();

        for (String key: projects.keySet()) {
            if (projects.get(key).equals(projectName)) {
                return key;
            }
        }

        throw new ParameterException("\nCould not find a CP4D project matching the provided project name\n");
    }

    private Cp4dFingerprintComparison calculateProjectDifferences(DataStageExport export) throws IOException, AssetTypeNotSupportedException {

        ChangeDetectionService changeDetectionService = new ChangeDetectionService(migrationClient, projectId);
        Cp4dFingerprintComparison comparison = changeDetectionService.calculateFingerprintComparison(export);

        return comparison;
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