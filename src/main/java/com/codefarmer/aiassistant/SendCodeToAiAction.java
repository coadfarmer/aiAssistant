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

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 右键菜单：把选中代码 + 相关方法 + 相关类（仅字段），组装成 prompt，发到聊天窗口输入框。
 */
public class SendCodeToAiAction extends AnAction implements DumbAware {

    /** 最大下钻深度（0 = 当前方法，1 = 子方法，2 = 子方法的子方法 ...） */
    private static final int MAX_DEPTH = 2;
    /** 最多收集的方法数量，防止爆炸 */
    private static final int MAX_METHODS = 80;
    /** 最多收集的类数量 */
    private static final int MAX_CLASSES = 80;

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

        // 2. 收集相关方法（包含 rootMethod 自己 + 子方法；接口方法会展开到实现类）
        Set<PsiMethod> relatedMethods = new LinkedHashSet<>();
        if (rootMethod != null) {
            collectRelatedMethods(project, rootMethod, 0, relatedMethods);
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
        prompt.append("请你帮助我分析下面这段 Java 代码以及它相关的上下文。\n\n");

        // 目标代码片段
        prompt.append("【目标代码片段】\n");
        prompt.append("```java\n").append(selectedText).append("\n```\n\n");

        // 相关方法定义
        if (!relatedMethods.isEmpty()) {
            prompt.append("【相关方法定义】\n");
            for (PsiMethod method : relatedMethods) {
                PsiClass clazz = method.getContainingClass();
                String className = clazz != null ? clazz.getQualifiedName() : "<unknown>";
                prompt.append("// From class: ").append(className).append("\n");
                prompt.append("```java\n").append(method.getText()).append("\n```\n\n");
            }
        }

        // 相关类定义（仅字段，省略 getter/setter 等方法）
        if (!relatedClasses.isEmpty()) {
            prompt.append("【相关类定义（仅保留字段）】\n");
            for (PsiClass clazz : relatedClasses) {
                String className = clazz.getQualifiedName();
                prompt.append("// Class: ").append(className).append("\n");
                prompt.append("```java\n").append(dumpClassEssential(clazz)).append("\n```\n\n");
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
     * 收集根方法 + 子方法（递归），仅限项目源码中的方法。
     * 如果是 interface 方法，会自动展开到所有实现类的 override 方法。
     */
    private void collectRelatedMethods(Project project,
                                       PsiMethod method,
                                       int depth,
                                       Set<PsiMethod> acc) {
        if (method == null) return;
        if (depth > MAX_DEPTH) return;
        if (acc.size() >= MAX_METHODS) return;

        // 如果是接口方法，优先找实现类里的实现方法
        if (isInterfaceMethod(method)) {
            Set<PsiMethod> implMethods = findImplementationMethods(project, method);
            if (!implMethods.isEmpty()) {
                for (PsiMethod impl : implMethods) {
                    collectRelatedMethods(project, impl, depth, acc);
                }
                // 接口方法可以选择不加入 acc，避免重复；如果你想保留接口声明，可以在这里 acc.add(method)
                return;
            }
            // 没有实现类，就当成普通方法继续向下（前提是它在项目源码中）
        }

        if (!isInProjectSource(project, method)) {
            // 不在项目源码里（比如 Maven 依赖中的方法），直接跳过
            return;
        }

        if (!acc.add(method)) {
            // 已经加入过了，避免死循环
            return;
        }

        // 遍历方法体里的所有方法调用
        method.accept(new JavaRecursiveElementVisitor() {
            @Override
            public void visitMethodCallExpression(PsiMethodCallExpression expression) {
                super.visitMethodCallExpression(expression);
                if (acc.size() >= MAX_METHODS) return;

                PsiMethod target = expression.resolveMethod();
                if (target != null) {
                    collectRelatedMethods(project, target, depth + 1, acc);
                }
            }
        });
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
