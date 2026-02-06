package com.codefarmer.aiassistant;

import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.editor.Caret;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.OverridingMethodsSearch;
import com.intellij.psi.util.PsiTreeUtil;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 右键菜单：把选中代码 + 相关方法 + 相关类（仅字段），组装成 prompt，发到聊天窗口输入框。
 */
public class SendCodeToAiAction extends AnAction implements DumbAware {

    /** 最多收集的方法数量，防止爆炸 */
    private static final int MAX_METHODS = 120;
    /** 最多收集的类数量 */
    private static final int MAX_CLASSES = 80;

    /** AI 自主决策模式下的硬性上限 */
    private static final int MAX_AI_STEPS = 8;

    @Override
    public void actionPerformed(AnActionEvent e) {
        Project project = e.getProject();
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        PsiFile psiFile = e.getData(CommonDataKeys.PSI_FILE);

        if (project == null || editor == null || psiFile == null) {
            return;
        }

        // 1. 找选中的文本 / 当前方法
        String selectedText = editor.getSelectionModel().getSelectedText();
        int baseOffset;
        PsiMethod rootMethod = null;

        if (selectedText != null && !selectedText.trim().isEmpty()) {
            baseOffset = editor.getSelectionModel().getSelectionStart();
            PsiElement elementAt = psiFile.findElementAt(baseOffset);
            rootMethod = PsiTreeUtil.getParentOfType(elementAt, PsiMethod.class);
        } else {
            Caret caret = editor.getCaretModel().getCurrentCaret();
            baseOffset = caret.getOffset();
            PsiElement elementAt = psiFile.findElementAt(baseOffset);
            rootMethod = PsiTreeUtil.getParentOfType(elementAt, PsiMethod.class);
            if (rootMethod != null) {
                selectedText = rootMethod.getText();
            }
        }

        if (selectedText == null || selectedText.trim().isEmpty()) {
            Messages.showInfoMessage(
                    project,
                    "请先选中一段代码，或把光标放在一个方法内部。",
                    "没有可发送的代码"
            );
            return;
        }

        String question = Messages.showMultilineInputDialog(
                project,
                "请输入你想让 AI 回答的问题（用于决定是否继续下钻分析）",
                "AI 分析问题",
                "",
                null,
                null
        );
        if (question == null) {
            return;
        }
        question = question.trim();

        // 2. 收集相关方法（包含 rootMethod 自己 + AI 决策下钻）
        Set<PsiMethod> relatedMethods = new LinkedHashSet<>();
        List<String> decisionLogs = new ArrayList<>();
        if (rootMethod != null) {
            collectRelatedMethodsAdaptive(project, rootMethod, question, relatedMethods, decisionLogs);
        }

        // 3. 收集相关类（从方法的参数/返回值/局部变量/调用者类型里抽取）
        Set<PsiClass> relatedClasses = new LinkedHashSet<>();
        for (PsiMethod method : relatedMethods) {
            collectClassesFromMethodSignature(project, method, relatedClasses);
            collectClassesFromMethodBody(project, method, relatedClasses);
        }

        // 根方法所在类也加进去
        if (rootMethod != null) {
            PsiClass rootClass = rootMethod.getContainingClass();
            if (rootClass != null && isInProjectSource(project, rootClass)) {
                relatedClasses.add(rootClass);
            }
        }

        // 4. 组装 prompt
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一名资深 Java 开发，请根据上下文回答问题。\\n\\n");
        if (!question.isEmpty()) {
            prompt.append("【用户问题】\\n").append(question).append("\\n\\n");
        }

        // 目标代码片段
        prompt.append("【目标代码片段】\\n");
        prompt.append("```java\\n").append(selectedText).append("\\n```\\n\\n");

        // AI 决策轨迹
        if (!decisionLogs.isEmpty()) {
            prompt.append("【下钻决策轨迹】\\n");
            for (String log : decisionLogs) {
                prompt.append("- ").append(log).append("\\n");
            }
            prompt.append("\\n");
        }

        // 相关方法定义
        if (!relatedMethods.isEmpty()) {
            prompt.append("【相关方法定义】\\n");
            for (PsiMethod method : relatedMethods) {
                PsiClass clazz = method.getContainingClass();
                String className = clazz != null ? clazz.getQualifiedName() : "<unknown>";
                prompt.append("// From class: ").append(className).append("\\n");
                prompt.append("```java\\n").append(method.getText()).append("\\n```\\n\\n");
            }
        }

        // 相关类定义（仅字段，省略 getter/setter 等方法）
        if (!relatedClasses.isEmpty()) {
            prompt.append("【相关类定义（仅保留字段）】\\n");
            for (PsiClass clazz : relatedClasses) {
                String className = clazz.getQualifiedName();
                prompt.append("// Class: ").append(className).append("\\n");
                prompt.append("```java\\n").append(dumpClassEssential(clazz)).append("\\n```\\n\\n");
            }
        }

        // 5. 写到聊天窗口的输入框
        ChatToolWindowPanel panel = ChatWindowService.getInstance(project).getPanel();
        if (panel == null) {
            Messages.showInfoMessage(
                    project,
                    "AI 聊天窗口尚未初始化，请先打开右侧的 \"AI Assistant\" 工具窗口。",
                    "提示"
            );
            return;
        }

        panel.setInputText(prompt.toString());
    }

    @Override
    public void update(AnActionEvent e) {
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        e.getPresentation().setEnabledAndVisible(editor != null);
    }

    // ===================== 方法收集逻辑 =====================

    /**
     * AI 风格下钻：
     * 1) 先判断当前方法是否已足够回答问题；
     * 2) 不够则在调用的方法中按相关性挑选分支继续；
     * 3) 若无法判断则遍历所有分支。
     */
    private void collectRelatedMethodsAdaptive(Project project,
                                               PsiMethod rootMethod,
                                               String question,
                                               Set<PsiMethod> acc,
                                               List<String> decisionLogs) {
        recordMethod(project, rootMethod, acc);

        Queue<PsiMethod> queue = new ArrayDeque<>();
        Set<PsiMethod> expanded = new HashSet<>();
        queue.add(rootMethod);

        int step = 0;
        while (!queue.isEmpty() && step < MAX_AI_STEPS && acc.size() < MAX_METHODS) {
            PsiMethod current = queue.poll();
            if (current == null || !expanded.add(current)) {
                continue;
            }

            if (question != null && !question.isBlank() && isQuestionCoveredByMethod(question, current)) {
                decisionLogs.add(String.format("步骤 %d：在 %s 判断当前上下文已足够回答问题，停止继续下钻该分支。", step + 1, methodRef(current)));
                continue;
            }

            List<PsiMethod> candidates = resolveCalledMethods(project, current);
            if (candidates.isEmpty()) {
                decisionLogs.add(String.format("步骤 %d：%s 未解析到可继续下钻的方法。", step + 1, methodRef(current)));
                step++;
                continue;
            }

            List<PsiMethod> prioritized = prioritizeCandidates(question, candidates);
            if (prioritized.size() == candidates.size()) {
                decisionLogs.add(String.format("步骤 %d：%s 无法明确判断最佳分支，按遍历策略继续。", step + 1, methodRef(current)));
            } else {
                String picked = prioritized.stream().map(this::methodRef).collect(Collectors.joining(", "));
                decisionLogs.add(String.format("步骤 %d：%s 选择高相关分支 -> %s", step + 1, methodRef(current), picked));
            }

            for (PsiMethod next : prioritized) {
                if (acc.size() >= MAX_METHODS) {
                    break;
                }
                if (recordMethod(project, next, acc)) {
                    queue.add(next);
                }
            }
            step++;
        }

        if (step >= MAX_AI_STEPS) {
            decisionLogs.add("达到最大下钻步数上限，停止继续分析以防上下文膨胀。");
        }
    }

    private boolean recordMethod(Project project, PsiMethod method, Set<PsiMethod> acc) {
        if (method == null || !isInProjectSource(project, method) || acc.size() >= MAX_METHODS) {
            return false;
        }

        if (isInterfaceMethod(method)) {
            Set<PsiMethod> implMethods = findImplementationMethods(project, method);
            if (!implMethods.isEmpty()) {
                boolean added = false;
                for (PsiMethod impl : implMethods) {
                    if (acc.size() >= MAX_METHODS) break;
                    added |= acc.add(impl);
                }
                return added;
            }
        }

        return acc.add(method);
    }

    private List<PsiMethod> resolveCalledMethods(Project project, PsiMethod method) {
        LinkedHashSet<PsiMethod> result = new LinkedHashSet<>();

        method.accept(new JavaRecursiveElementVisitor() {
            @Override
            public void visitMethodCallExpression(PsiMethodCallExpression expression) {
                super.visitMethodCallExpression(expression);
                PsiMethod target = expression.resolveMethod();
                if (target == null) {
                    return;
                }
                if (isInterfaceMethod(target)) {
                    result.addAll(findImplementationMethods(project, target));
                } else if (isInProjectSource(project, target)) {
                    result.add(target);
                }
            }
        });

        return new ArrayList<>(result);
    }

    private List<PsiMethod> prioritizeCandidates(String question, List<PsiMethod> candidates) {
        if (question == null || question.isBlank()) {
            return candidates;
        }

        List<String> questionTokens = tokenize(question);
        Map<PsiMethod, Integer> scores = new LinkedHashMap<>();

        int maxScore = 0;
        for (PsiMethod method : candidates) {
            String text = method.getText();
            int score = 0;
            for (String token : questionTokens) {
                if (text.contains(token) || method.getName().toLowerCase(Locale.ROOT).contains(token)) {
                    score++;
                }
            }
            scores.put(method, score);
            maxScore = Math.max(maxScore, score);
        }

        if (maxScore <= 0) {
            return candidates;
        }

        List<PsiMethod> filtered = new ArrayList<>();
        for (PsiMethod method : candidates) {
            if (scores.getOrDefault(method, 0) == maxScore) {
                filtered.add(method);
            }
        }
        return filtered.isEmpty() ? candidates : filtered;
    }

    private boolean isQuestionCoveredByMethod(String question, PsiMethod method) {
        List<String> tokens = tokenize(question);
        if (tokens.isEmpty()) {
            return false;
        }

        String methodText = method.getText().toLowerCase(Locale.ROOT);
        long matched = tokens.stream().filter(methodText::contains).count();

        // 命中 70% 以上关键词，认为当前方法已足够回答
        return matched >= Math.ceil(tokens.size() * 0.7);
    }

    private List<String> tokenize(String input) {
        if (input == null || input.isBlank()) {
            return Collections.emptyList();
        }

        String[] raw = input.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}_]+");
        List<String> tokens = new ArrayList<>();
        for (String token : raw) {
            if (token.length() >= 2) {
                tokens.add(token);
            }
        }
        return tokens;
    }

    private String methodRef(PsiMethod method) {
        PsiClass clazz = method.getContainingClass();
        String className = clazz != null ? clazz.getName() : "<unknown>";
        return className + "." + method.getName() + "()";
    }

    /** 判断是不是 interface 上声明的方法 */
    private boolean isInterfaceMethod(PsiMethod method) {
        PsiClass clazz = method.getContainingClass();
        return clazz != null && clazz.isInterface();
    }

    /**
     * 查找某个方法在项目源码中的所有实现（OverridingMethodsSearch）。
     * 比如 UserManageService.querySellerList(...) -> UserManageServiceImpl.querySellerList(...)
     */
    private Set<PsiMethod> findImplementationMethods(Project project, PsiMethod interfaceMethod) {
        Set<PsiMethod> result = new LinkedHashSet<>();
        if (interfaceMethod == null || !isInterfaceMethod(interfaceMethod)) {
            return result;
        }

        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        OverridingMethodsSearch.search(interfaceMethod, scope, true).forEach(impl -> {
            if (result.size() >= MAX_METHODS) return false;
            if (isInProjectSource(project, impl)) {
                result.add(impl);
            }
            return true;
        });

        return result;
    }

    // ===================== 类收集逻辑 =====================

    /** 从方法签名（参数 + 返回值）中收集类型对应的类 */
    private void collectClassesFromMethodSignature(Project project,
                                                   PsiMethod method,
                                                   Set<PsiClass> acc) {
        if (acc.size() >= MAX_CLASSES) return;

        // 参数类型
        for (PsiParameter parameter : method.getParameterList().getParameters()) {
            addClassFromType(project, parameter.getType(), acc);
            if (acc.size() >= MAX_CLASSES) return;
        }

        // 返回值类型
        PsiType returnType = method.getReturnType();
        addClassFromType(project, returnType, acc);
    }

    /** 从方法体中收集局部变量类型、调用者（qualifier）类型 */
    private void collectClassesFromMethodBody(Project project,
                                              PsiMethod method,
                                              Set<PsiClass> acc) {
        if (acc.size() >= MAX_CLASSES) return;

        method.accept(new JavaRecursiveElementVisitor() {

            @Override
            public void visitLocalVariable(PsiLocalVariable variable) {
                super.visitLocalVariable(variable);
                if (acc.size() >= MAX_CLASSES) return;
                addClassFromType(project, variable.getType(), acc);
            }

            @Override
            public void visitMethodCallExpression(PsiMethodCallExpression expression) {
                super.visitMethodCallExpression(expression);
                if (acc.size() >= MAX_CLASSES) return;

                // userManageService.updateOperationStatus(...) 里的 userManageService 类型
                PsiExpression qualifier = expression.getMethodExpression().getQualifierExpression();
                if (qualifier != null) {
                    PsiType qualifierType = qualifier.getType();
                    addClassFromType(project, qualifierType, acc);
                }
            }
        });
    }

    /** 从 PsiType 解析出 PsiClass 并加入集合，仅限项目源码 */
    private void addClassFromType(Project project, PsiType type, Set<PsiClass> acc) {
        if (type == null || acc.size() >= MAX_CLASSES) return;

        if (type instanceof PsiClassType) {
            PsiClass psiClass = ((PsiClassType) type).resolve();
            if (psiClass != null && isInProjectSource(project, psiClass)) {
                acc.add(psiClass);
            }
        }
    }

    /** 判断元素是否在“本项目源码”里，而不是 Maven 依赖 / JDK */
    private boolean isInProjectSource(Project project, PsiElement element) {
        PsiFile psiFile = element.getContainingFile();
        if (psiFile == null) return false;
        VirtualFile vFile = psiFile.getVirtualFile();
        if (vFile == null) return false;

        ProjectFileIndex index = ProjectRootManager.getInstance(project).getFileIndex();

        // 只要在 source content 里，且不是 library classes / library sources
        return index.isInSourceContent(vFile)
                && !index.isInLibraryClasses(vFile)
                && !index.isInLibrarySource(vFile);
    }

    // ===================== 类精简输出 =====================

    /**
     * 输出简化后的类定义：
     *   - 只保留字段（属性）
     *   - 不输出任何方法（getter/setter/toString 等全部省略）
     */
    private String dumpClassEssential(PsiClass clazz) {
        StringBuilder sb = new StringBuilder();

        String className = clazz.getName();
        sb.append("class ").append(className).append(" {\n");

        for (PsiField field : clazz.getFields()) {
            PsiType type = field.getType();
            String typeStr = type.getPresentableText();
            String name = field.getName();

            sb.append("    ").append(typeStr).append(" ").append(name).append(";\n");
        }

        sb.append("}\n");
        return sb.toString();
    }
}
