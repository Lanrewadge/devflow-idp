package com.devflow.deployer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.springframework.stereotype.Component;

/** The GitOps repository Argo CD syncs from; every change is a commit pushed to the branch, never a direct cluster write. */
@Component
public class GitOpsRepository {

    private static final PersonIdent AUTHOR = new PersonIdent("DevFlow", "devflow@devflow.internal");
    private static final int PUSH_ATTEMPTS = 3;

    private final DeployerProperties props;
    private final CredentialsProvider credentials;
    private Git git;

    public GitOpsRepository(DeployerProperties props) {
        this.props = props;
        this.credentials = new UsernamePasswordCredentialsProvider(props.gitopsUsername(),
                props.gitopsPassword() == null ? "" : props.gitopsPassword());
    }

    /** Applies the change on top of the latest branch head and pushes; a concurrent push makes it re-sync and try again. */
    public synchronized String commit(String message, Consumer<Path> change) {
        for (int attempt = 1; ; attempt++) {
            try {
                sync();
                change.accept(repo().getRepository().getWorkTree().toPath());
                repo().add().addFilepattern(".").call();
                repo().add().addFilepattern(".").setUpdate(true).call();
                if (repo().status().call().isClean()) {
                    return head();
                }
                RevCommit commit = repo().commit().setMessage(message).setAuthor(AUTHOR).setCommitter(AUTHOR).call();
                if (pushed(repo().push().setCredentialsProvider(credentials).setRemote("origin").call())) {
                    return commit.getName();
                }
                if (attempt == PUSH_ATTEMPTS) {
                    throw new IllegalStateException("Push to " + props.gitopsUrl() + " was rejected " + PUSH_ATTEMPTS + " times");
                }
            } catch (GitAPIException e) {
                throw new IllegalStateException("GitOps repository error: " + e.getMessage(), e);
            }
        }
    }

    /** The newest commit on the branch whose message contains the trailer, e.g. "Deploy-Id: 1234". */
    public synchronized Optional<RevCommit> find(String trailer) {
        try {
            sync();
            for (RevCommit c : repo().log().setMaxCount(500).call()) {
                if (c.getFullMessage().lines().anyMatch(line -> line.equals(trailer))) {
                    return Optional.of(c);
                }
            }
            return Optional.empty();
        } catch (GitAPIException e) {
            throw new IllegalStateException("GitOps repository error: " + e.getMessage(), e);
        }
    }

    /** A file as it is on the branch head now, or empty when it does not exist. */
    public synchronized Optional<String> current(String path) {
        try {
            sync();
            Path file = repo().getRepository().getWorkTree().toPath().resolve(path);
            return Files.exists(file) ? Optional.of(Files.readString(file)) : Optional.empty();
        } catch (GitAPIException e) {
            throw new IllegalStateException("GitOps repository error: " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A file as it was in the parent of the given commit, or empty when it did not exist yet. */
    public synchronized Optional<String> beforeCommit(String commitId, String path) {
        try (RevWalk walk = new RevWalk(repo().getRepository()); ObjectReader reader = repo().getRepository().newObjectReader()) {
            RevCommit commit = walk.parseCommit(ObjectId.fromString(commitId));
            if (commit.getParentCount() == 0) {
                return Optional.empty();
            }
            RevCommit parent = walk.parseCommit(commit.getParent(0));
            try (TreeWalk tree = TreeWalk.forPath(reader, path, parent.getTree())) {
                if (tree == null) {
                    return Optional.empty();
                }
                return Optional.of(new String(reader.open(tree.getObjectId(0)).getBytes(), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void write(Path root, Map<String, String> files) {
        files.forEach((relative, content) -> {
            try {
                Path file = root.resolve(relative);
                Files.createDirectories(file.getParent());
                Files.writeString(file, content);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    public static void delete(Path root, String directory) {
        Path dir = root.resolve(directory);
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void sync() throws GitAPIException {
        repo().fetch().setCredentialsProvider(credentials).setRemote("origin").call();
        repo().reset().setMode(ResetCommand.ResetType.HARD).setRef("origin/" + props.gitopsBranch()).call();
        repo().clean().setCleanDirectories(true).setForce(true).call();
    }

    private String head() {
        try {
            return repo().getRepository().resolve("HEAD").getName();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean pushed(Iterable<PushResult> results) {
        for (PushResult result : results) {
            for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                if (update.getStatus() != RemoteRefUpdate.Status.OK && update.getStatus() != RemoteRefUpdate.Status.UP_TO_DATE) {
                    return false;
                }
            }
        }
        return true;
    }

    private Git repo() {
        if (git != null) {
            return git;
        }
        Path dir = props.workDir();
        try {
            if (Files.isDirectory(dir.resolve(".git"))) {
                git = Git.open(dir.toFile());
            } else {
                Files.createDirectories(dir);
                git = Git.cloneRepository().setURI(props.gitopsUrl()).setDirectory(dir.toFile()).setBranch(props.gitopsBranch())
                        .setCredentialsProvider(credentials).call();
            }
            return git;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (GitAPIException e) {
            throw new IllegalStateException("Cannot clone " + props.gitopsUrl() + ": " + e.getMessage(), e);
        }
    }
}
