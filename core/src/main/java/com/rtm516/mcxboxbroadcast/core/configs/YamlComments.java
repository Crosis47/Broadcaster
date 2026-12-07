package com.rtm516.mcxboxbroadcast.core.configs;

import org.spongepowered.configurate.CommentedConfigurationNode;
import org.spongepowered.configurate.ConfigurateException;
import org.spongepowered.configurate.yaml.internal.snakeyaml.LoaderOptions;
import org.spongepowered.configurate.yaml.internal.snakeyaml.Yaml;
import org.spongepowered.configurate.yaml.internal.snakeyaml.comments.CommentLine;
import org.spongepowered.configurate.yaml.internal.snakeyaml.comments.CommentType;
import org.spongepowered.configurate.yaml.internal.snakeyaml.error.YAMLException;
import org.spongepowered.configurate.yaml.internal.snakeyaml.nodes.MappingNode;
import org.spongepowered.configurate.yaml.internal.snakeyaml.nodes.Node;
import org.spongepowered.configurate.yaml.internal.snakeyaml.nodes.ScalarNode;
import org.spongepowered.configurate.yaml.internal.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Configurate imports block comments. Attach inline and trailing comments before moving nodes. */
final class YamlComments {
    private YamlComments() {
    }

    static void retain(Path source, CommentedConfigurationNode document) throws ConfigurateException {
        LoaderOptions options = new LoaderOptions();
        options.setAcceptTabs(true);
        options.setCodePointLimit(Integer.MAX_VALUE);
        options.setProcessComments(true);
        try (var reader = Files.newBufferedReader(source)) {
            Node root = new Yaml(options).compose(reader);
            if (root != null) {
                retain(root, document, Collections.newSetFromMap(new IdentityHashMap<>()));
            }
        } catch (IOException | YAMLException e) {
            throw new ConfigurateException(document, "Could not read migration comments", e);
        }
    }

    private static void retain(Node source, CommentedConfigurationNode destination, Set<Node> visited) {
        if (!visited.add(source)) {
            return;
        }
        append(destination, source.getInLineComments());
        append(destination, source.getEndComments());
        if (source instanceof MappingNode map) {
            for (var entry : map.getValue()) {
                if (entry.getKeyNode() instanceof ScalarNode key) {
                    CommentedConfigurationNode child = destination.childrenMap().get(key.getValue());
                    if (child != null) {
                        append(child, key.getInLineComments());
                        retain(entry.getValueNode(), child, visited);
                    }
                }
            }
        } else if (source instanceof SequenceNode list) {
            var children = destination.childrenList();
            for (int i = 0; i < Math.min(children.size(), list.getValue().size()); i++) {
                retain(list.getValue().get(i), children.get(i), visited);
            }
        }
    }

    private static void append(CommentedConfigurationNode node, List<CommentLine> comments) {
        if (comments == null) {
            return;
        }
        String text = node.comment();
        for (CommentLine comment : comments) {
            if (comment.getCommentType() != CommentType.BLANK_LINE) {
                String line = comment.getValue().stripLeading();
                text = text == null ? line : text + "\n" + line;
            }
        }
        node.comment(text);
    }
}
