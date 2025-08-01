package com.datamigrators.mettle.command;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.file.Paths;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

import com.beust.jcommander.IParametersValidator;
import com.beust.jcommander.Parameter;
import com.beust.jcommander.ParameterException;
import com.beust.jcommander.Parameters;
import com.datamigrators.mettle.command.annotations.Command;
import com.datamigrators.mettle.command.api.RunnableCommand;
import com.datamigrators.mettle.command.api.validators.MutuallyExcludeProjectOrProjectId;
import com.datamigrators.mettle.exception.ReadAssetRepositoryException;
import com.datamigrators.mettle.nextgen.deploy.AssetImporter;
import com.datamigrators.mettle.nextgen.deploy.AssetTypeNotSupportedException;
import com.datamigrators.mettle.nextgen.migration.MigrationCache;
import com.datamigrators.mettle.nextgen.repository.cams.Cp4dInstance;
import com.datamigrators.mettle.nextgen.repository.datastage.DataStageExport;
import com.datamigrators.nextgen.client.authentication.Authenticator;
import com.datamigrators.nextgen.client.ClientFactory;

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
    private String username;

    @Parameter(names = "-api-key", description = "CP4D/CP4DaaS API key", required = true)
    private String apiKey;

    @Parameter(names = "-include-job-in-test-name", description = "Test case names will include the job name in the jUnit reports", required = false)
    protected Boolean includeJobInTestName = false;

    protected MigrationCache cache = null;

    @Override
    public void execute(PrintStream out, PrintStream err) throws KeyManagementException, NoSuchAlgorithmException, IOException, ReadAssetRepositoryException, URISyntaxException, AssetTypeNotSupportedException {

        ClientFactory clientFactory = null;
        AssetImporter importer = null;
        try {

            out.println("Authenticating with CP4D...");

            clientFactory = new ClientFactory(baseUrl);

            final Authenticator authenticator = clientFactory.createAuthenticator(username, apiKey);
            
            if (projectId == null)
                projectId = getProjectId(projectName, clientFactory, authenticator);

            File compilationLogs = new File("log/compilation");
            File importLogs = new File("log/import");

            DataStageExport export = new DataStageExport(Paths.get(assetsPath));

            importer = new AssetImporter(clientFactory, authenticator, projectId, importLogs.getAbsolutePath(), includeJobInTestName, out, err);
            // TODO: handle status from `importer.run()`
            importer.run(export);

            out.println("\nDone.");

        } catch (KeyManagementException e) {
            err.println("\nError authenticating with CP4D. Please ensure you are providing a valid API key.");
            throw e;
        } catch (NoSuchAlgorithmException e) {
            err.println("\nError occurred with CP4D authentication:");
            throw e;
        } catch (IOException e) {
            err.println(e.getMessage());
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("\nFailed due to thread interrupt. Assets may have still been imported.");
        } catch (ReadAssetRepositoryException e) {
            err.println(e.getMessage());
            throw e;
        } catch (URISyntaxException e) {
            throw e;
        } catch (AssetTypeNotSupportedException e) {
            err.println(e.getMessage());
            throw e;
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