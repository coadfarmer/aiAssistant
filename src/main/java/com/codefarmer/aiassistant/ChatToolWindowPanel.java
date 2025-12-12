package com.codefarmer.aiassistant;

import com.intellij.openapi.project.Project;

import javax.swing.*;
import java.awt.*;

public class ChatToolWindowPanel extends JPanel {

    private final JTextArea chatHistoryArea;
    private final JTextArea inputArea;
    private final JButton sendButton;
    private final Project project;

    public ChatToolWindowPanel(Project project) {
        super(new BorderLayout());
        this.project = project;

        chatHistoryArea = new JTextArea();
        chatHistoryArea.setEditable(false);
        chatHistoryArea.setLineWrap(true);
        JScrollPane historyScroll = new JScrollPane(chatHistoryArea);

        inputArea = new JTextArea(4, 20);
        inputArea.setLineWrap(true);
        JScrollPane inputScroll = new JScrollPane(inputArea);

        sendButton = new JButton("Send");
        sendButton.addActionListener(e -> onSend());

        JPanel bottomPanel = new JPanel(new BorderLayout());
        bottomPanel.add(inputScroll, BorderLayout.CENTER);
        bottomPanel.add(sendButton, BorderLayout.EAST);

        add(historyScroll, BorderLayout.CENTER);
        add(bottomPanel, BorderLayout.SOUTH);

        // 注册到 Project Service，方便 Action 使用
        ChatWindowService.getInstance(project).setPanel(this);
    }

    private void onSend() {
        String msg = inputArea.getText().trim();
        if (!msg.isEmpty()) {
            appendUserMessage(msg);
            // TODO：这里以后改成真正调用 AI 接口
            appendAiMessage("（暂时本地 echo）你发送了：\n" + msg);
            inputArea.setText("");
        }
    }

    public void appendUserMessage(String msg) {
        chatHistoryArea.append("You:\n" + msg + "\n\n");
        chatHistoryArea.setCaretPosition(chatHistoryArea.getDocument().getLength());
    }

    public void appendAiMessage(String msg) {
        chatHistoryArea.append("AI:\n" + msg + "\n\n");
        chatHistoryArea.setCaretPosition(chatHistoryArea.getDocument().getLength());
    }

    public void setInputText(String msg) {
        inputArea.setText(msg);
        inputArea.requestFocus();
        inputArea.setCaretPosition(inputArea.getDocument().getLength());
    }

    public void appendToInput(String msg) {
        inputArea.append(msg);
        inputArea.requestFocus();
        inputArea.setCaretPosition(inputArea.getDocument().getLength());
    }
}
