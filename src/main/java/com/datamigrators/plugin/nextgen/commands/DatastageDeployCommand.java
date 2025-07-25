package com.datamigrators.plugin.nextgen.commands;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Paths;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import com.bmsquire.plugin.annotations.PluginImplementation;
import com.bmsquire.plugin.api.Command;
import com.bmsquire.plugin.api.PluginLogger;
import com.datamigrators.mettle.exception.ReadAssetRepositoryException;
import com.datamigrators.mettle.nextgen.deploy.AssetImporter;
import com.datamigrators.mettle.nextgen.migration.MigrationCache;
import com.datamigrators.mettle.nextgen.repository.cams.Cp4dInstance;
import com.datamigrators.mettle.nextgen.repository.datastage.DataStageExport;
import com.datamigrators.nextgen.client.authentication.Authenticator;
import com.datamigrators.nextgen.client.ClientFactory;

@PluginImplementation
public class DatastageDeployCommand implements Command {

    @Parameter(names = "-project-name", description = "The name of the CP4D project to import into (required when -project-id not provided)", required = false)
    protected String projectName;

    @Parameter(names = "-project-id", description = "The ID of the CP4D project to import into (required when -project-name not provided)", required = false)
    protected String projectId;

    @Parameter(names = "-url", description = "The base URL of the CP4D instance", required = true)
    protected String baseUrl;

    @Parameter(names = "-assets", description = "Path to DataStage export zip file or directory", required = true)
    protected String assetsPath;

    @Parameter(names = "-user", description = "CP4D/CP4DaaS username", required = true)
    private String username;

    @Parameter(names = "-api-key", description = "CP4D/CP4DaaS API key", required = true)
    private String apiKey;

    @Parameter(names = "-include-job-in-test-name", description = "Test case names will include the job name in the jUnit reports", required = false)
    protected Boolean includeJobInTestName = false;

    protected MigrationCache cache = null;

    PluginLogger logger;

    @Override
    public String getNamespace() {
        return "nextgen";
    }

    @Override
    public String getName() {
        return "deploy";
    }

    @Override
    public String getDescription() {
        return "Import DataStage assets into a CP4D project";
    }

    @Override
    public void reset() {
        projectName = null;
        baseUrl = null;
        assetsPath = null;
    }

    @Override
    public void validate() {
        File export = new File(assetsPath);
        if (!export.isDirectory() && !export.isFile()) {
            throw new ParameterException("\n-assets parameter is not a valid file or directory\n");
        }

        if (projectId == null && projectName == null) {
            throw new ParameterException("\nOne of -project-id or -project-name must be provided\n");
        }
    }

    @Override
    public boolean execute(PluginLogger logger) {    
        this.logger = logger;

        boolean success = false;
        ClientFactory clientFactory = null;
        AssetImporter importer = null;
        try {

            logger.info("Authenticating with CP4D...");

            clientFactory = new ClientFactory(baseUrl);

            final Authenticator authenticator = clientFactory.createAuthenticator(username, apiKey);
            
            if (projectId == null)
                projectId = getProjectId(projectName, clientFactory, authenticator);

            File compilationLogs = new File("log/compilation");
            File importLogs = new File("log/import");

            DataStageExport export = new DataStageExport(Paths.get(assetsPath));

            importer = new AssetImporter(clientFactory, authenticator, projectId, logger, importLogs.getAbsolutePath(), includeJobInTestName);
            success = importer.run(export);

            logger.info("\nDone.");
            return success;

        } catch (KeyManagementException e) {
            logger.error("\nError authenticating with CP4D. Please ensure you are providing a valid API key.");
            logger.debug(e.getStackTrace().toString());
            return false;
        } catch (NoSuchAlgorithmException e) {
            logger.error("\nError occurred with CP4D authentication:");
            logger.debug(e.getStackTrace().toString());
            return false;
        } catch (IOException e) {
            logger.error(e.getMessage());
            logger.debug(e.getStackTrace().toString());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.error("\nFailed due to thread interrupt. Assets may have still been imported.");
            return false;
        } catch (ReadAssetRepositoryException e) {
            logger.error(e.getMessage());
            logger.debug(e.getStackTrace().toString());
            return false;
        } catch (URISyntaxException e) {
            // TODO Auto-generated catch block
            e.printStackTrace();
            return false;
        } finally {

            if (clientFactory != null)
                clientFactory.shutdownNow();
        }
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

}