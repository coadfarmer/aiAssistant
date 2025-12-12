package com.codefarmer.aiassistant;

import com.intellij.openapi.components.Service;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@Service(Service.Level.PROJECT)
public final class ChatWindowService {

    private ChatToolWindowPanel panel;

    public static ChatWindowService getInstance(@NotNull Project project) {
        return project.getService(ChatWindowService.class);
    }

    public void setPanel(ChatToolWindowPanel panel) {
        this.panel = panel;
    }

    @Nullable
    public ChatToolWindowPanel getPanel() {
        return panel;
    }
}
