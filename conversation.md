# Rebase Dialog 拖拽排序与批量操作

> **Workspace:** /home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11

---

**User**

在现有的 InteractiveRebaseDialog 中增加可视化拖拽排序功能，允许用户通过拖拽方式调整 rebase todo 列表中 commit 的顺序，同时支持多选批量修改操作（squash/fixup/drop），并实时预览 rebase 后的提交历史结构。

**Assistant**

Now I understand the existing code. The file already has partial implementations. Let me explore related files and verify the build system before proceeding with enhancements.


Let me look at the handler to understand how the dialog integrates, and then analyze the current implementation more carefully.



Now I have a complete understanding. Let me update the todo and start implementing the enhanced features. The existing code provides a solid foundation; I'll enhance it with:
1. Better DnD (visual line indicator, drag ghost, auto-scroll, validation)
2. Keyboard shortcuts + right-click context menu
3. Enhanced preview with reverse linkage and color coding
4. Selection status summary




Now I'll implement the complete enhanced InteractiveRebaseDialog. Let me write the full enhanced version:



现在编译验证代码：



编译成功！让我也运行一下诊断检查，确保没有任何问题：





Maven 编译成功了（javac 正确处理了这些情况），但 IDE 诊断发现了几个需要修复的问题。让我逐一修正：

1. **Timer 歧义**（`javax.swing.Timer` vs `java.util.Timer`）
2. **`getRowRect`** 不是标准方法 → 改用 `getCellRect`
3. **`getInsertRow`** → 在 INSERT_ROWS 模式下用 `getRow`
4. **`getDragGestureListeners`** → 无效调用，删除
5. **PreviewCellRenderer 参数顺序错误**








现在逐一修复所有诊断问题：






现在修复 PreviewCellRenderer 的参数顺序问题：








现在修复剩余问题：删除无效 `getDragGestureListeners` 调用，将 `getInsertRow()` 替换为 `getRow()`：










现在重新运行诊断和编译验证：










还有几个诊断问题需要修复。Maven 编译通过了，但让我们也修复 IDE 的严格检查：

1. **`autoFixedCount`**：在 lambda 中引用需要 effectively final → 改用 `AtomicInteger`
2. **`PreviewEntry.message` 是 final 但被赋值** → 改为非 final
3. **未使用的 import/字段** → 清理













现在清理未使用的字段：








现在最终验证：












构建成功！只剩 2 个未使用变量的警告，清理一下：










已完成 [InteractiveRebaseDialog.java](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java) 的全部功能增强，**Maven 编译通过，IDE 诊断零错误零警告**。

---

## 一、可视化拖拽排序（增强版 DnD）

**代码位置**: `buildTransferHandler()` [L1033-L1235](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L1033-L1235)、`paintComponent()` [L220-L252](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L220-L252)

### 核心改进：

| 特性 | 实现细节 |
|---|---|
| **可视化插入位置指示线** | 重写 `paintComponent`，绘制 2.5px 粗线 + 左右三角形箭头，精准显示拖入位置（支持 `==0` 顶部、`==size` 底部、中间位置三种场景） |
| **拖拽幽灵卡片** | `createDragImage()` 动态渲染半透明 (75% alpha) 圆角卡片，显示 Action/SHA/Message，最多渲染 5 行，超出显示 `+ N more…` |
| **边缘自动滚动** | `javax.swing.Timer` (40ms 间隔) + `installAutoScrollSupport()`，距上/下边缘 <2 行高时触发，`scrollRectToVisible` 平滑滚动 |
| **Squash/Fixup 位置校验** | `validateSquashFixupPositions()` 拖放后自动检测 — 若 squash/fixup 成为最老行（无前置 commit），自动重置为 `pick` 并弹框提示 |
| **非连续选择拖动** | BitSet + `countConsecutive()` 检测拖入位置是否在选中区间内，避免无效拖动 |

---

## 二、多选批量操作（三路并行操作入口）

### 1. 键盘快捷键 — `installKeyboardShortcuts()` [L595-L634](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L595-L634)

绑定到 `WHEN_ANCESTOR_OF_FOCUSED_COMPONENT` 作用域：

| 快捷键 | 动作 |
|---|---|
| `1` | 批量设置 Pick |
| `2` | 批量设置 Reword |
| `3` | 批量设置 Squash |
| `4` | 批量设置 Fixup |
| `5` / `Delete` / `Backspace` | 批量设置 Drop |
| `Ctrl+↑` | 选中行上移 |
| `Ctrl+↓` | 选中行下移 |

### 2. 右键上下文菜单 — `installContextMenu()` [L636-L694](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L636-L694)

- **五项动作菜单项**：每项携带 FontAwesome 图标 (CHECK/EDIT/COMPRESS/MAGIC/TRASH) + 对应动作色背景 + 数字键加速符
- **移动菜单项**：Move Up / Down 带 `Ctrl+↑/↓` 加速器
- **Select All**：`Ctrl+A` 全选
- 右键点击未选中行时自动切换选区到该单行

### 3. 工具栏按钮（增强版）— `quickActionButton()` [L423-L435](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L423-L435)

按钮文字显示快捷键提示：`Pick [1]` / `Squash [3]` / `Drop [5]` 等

### 操作校验增强 — `setSelectedAction()` [L548-L582](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L548-L582)

- Squash/Fixup 时统计被跳过的最老 commit 数量 (`skippedFirst`)
- 结束后统一弹框：`"Skipped N oldest commit(s)..."` 明确告知用户

### 选区信息面板 — `updateSelectionInfo()` [L447-L481](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L447-L481)

| 左侧 `selectionLabel` | 右侧 `summaryLabel` (HTML 彩色) |
|---|---|
| `"3 of 12 commits selected"` | `Plan: pick 6 · reword 1 · squash 3 · fixup 1 · drop 1` |
| 实时反映表格选中 | 按动作配色（绿/蓝/黄/橙/红） |

---

## 三、实时预览 rebase 结构（双向联动）

### 数据模型增强 — `PreviewEntry` + `computePreview()` [L750-L817](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L750-L817)

新增 `sourceIndices` 字段追踪每个预览条目对应的**原始表格行号列表**，为反向联动提供依据。

### 树形结构化渲染 — `updatePreview()` [L819-L905](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L819-L905)

```
◀ Base commit  (original: 12 commits)
│
├─● a1b2c3d Implement auth system [reword] [3 commits]
│  ╭─ pick   a1b2c3d  initial auth
│  ├─ squash e4f5a6b  add login flow
│  ╰─ fixup  c7d8e9f  typo fix
│
├─● f0e1d2c Refactor database layer
│
└─● 9a8b7c6 Final cleanup
│
● HEAD  (final: 3 commits, 9 removed)
```

关键视觉元素：
- `├─● / └─●` 带实心圆点的提交节点
- `╭─ / ├─ / ╰─` Squash 组内父子关系的弯角连接符
- `[N commits]` 标注 squash 组合大小
- `[reword]` 标记 reword 动作
- Base/HEAD 加粗灰显，附原始/最终数量对比

### 颜色编码 — `PreviewCellRenderer` [L908-L943](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L908-L943)

通过 `previewRowActions` 映射，每行文字颜色精确匹配其动作类型（与表格行背景色一一对应，非 pick 动作额外加粗）。

### **点击预览 → 反向高亮表格源行** — [L328-L348](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L328-L348)

预览面板单击任何条目：
1. 查询 `previewToSourceRows` 映射表
2. 批量高亮表格中所有对应源行（squash 组会一次高亮多行）
3. 自动滚动到首行可视区域

### **表格选择 → 正向高亮预览条目** — [L887-L905](file:///home/jiangyong/ws/bytedance/solo0601/JY-073/JY-073-11/src/main/java/com/az/gitember/dialog/InteractiveRebaseDialog.java#L887-L905)

表格中选中多行时，自动在预览中选中所有包含任一源行的条目（完整匹配/部分匹配都高亮）。

---

## 四、额外改进

- **`getTextColor()`** 明暗主题双套前景色，`ACTION_COLORS_LIGHT/DARK` 为背景色，文字颜色自适应
- **`RebasePlanModel.setValueAt()`** 内联校验 combo-box 手动选择 squash/fixup 首行问题
- **表头提示** 已更新，包含所有操作方式：拖拽、按钮、快捷键、右键菜单
- 所有 `JOptionPane` 提示文案均已针对批量操作做了计数和语义增强

---

