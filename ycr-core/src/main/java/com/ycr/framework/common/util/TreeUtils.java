package com.ycr.framework.common.util;

import com.ycr.framework.common.model.BaseTreeCodeDTO;
import com.ycr.framework.common.model.BaseTreeDTO;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 树构建工具：把扁平列表组装成父子嵌套树。
 *
 * <p>支持两种组织方式：按 {@code id/parentId}（{@link #parseTree}）与按 {@code code/parentCode}
 * （{@link #parseTreeByCode}）。父节点不在集合中的节点会被当作顶层节点，避免数据丢失。</p>
 *
 * @author ycr
 */
public final class TreeUtils {

    private TreeUtils() {
    }

    /**
     * 按 id/parentId 构树。
     *
     * @param source     扁平节点列表
     * @param comparator 同层排序器，为 null 时按 id 数值升序
     * @param <T>        节点类型
     * @param <ID>       主键类型
     * @return 顶层节点列表（children 已递归填充）
     */
    public static <T extends BaseTreeDTO<T, ID>, ID> List<T> parseTree(List<T> source, Comparator<T> comparator) {
        if (source == null || source.isEmpty() || source.stream().allMatch(Objects::isNull)) {
            return Collections.emptyList();
        }
        Comparator<T> cmp = comparator != null ? comparator
                : Comparator.comparingLong(o -> Long.parseLong(String.valueOf(o.getId())));

        List<T> nodes = source.stream().filter(Objects::nonNull).collect(Collectors.toList());
        List<T> topNodes = nodes.stream().filter(n -> isEmpty(n.getParentId())).sorted(cmp).collect(Collectors.toList());
        List<T> childNodes = nodes.stream().filter(n -> !isEmpty(n.getParentId())).sorted(cmp).collect(Collectors.toList());

        Set<ID> ids = nodes.stream().map(BaseTreeDTO::getId).collect(Collectors.toSet());
        for (T node : nodes) {
            if (!isEmpty(node.getParentId()) && !ids.contains(node.getParentId())) {
                topNodes.add(node);
                childNodes.remove(node);
            }
        }
        topNodes.sort(cmp);
        if (childNodes.isEmpty()) {
            return topNodes;
        }
        Set<ID> assigned = new HashSet<>(childNodes.size());
        topNodes.forEach(top -> assembleChild(top, assigned, childNodes));
        return topNodes;
    }

    private static <T extends BaseTreeDTO<T, ID>, ID> void assembleChild(T parent, Set<ID> assigned, List<T> children) {
        List<T> childList = new ArrayList<>();
        children.stream()
                .filter(c -> !assigned.contains(c.getId()))
                .filter(c -> Objects.equals(c.getParentId(), parent.getId()))
                .forEach(c -> {
                    assigned.add(c.getId());
                    assembleChild(c, assigned, children);
                    childList.add(c);
                });
        parent.setChildren(childList.isEmpty() ? null : childList);
    }

    /**
     * 按 code/parentCode 构树。
     *
     * @param source     扁平节点列表
     * @param comparator 同层排序器，为 null 时不额外排序（保持过滤后顺序）
     * @param <T>        节点类型
     * @param <ID>       编码类型
     * @return 顶层节点列表（children 已递归填充）
     */
    public static <T extends BaseTreeCodeDTO<T, ID>, ID> List<T> parseTreeByCode(List<T> source, Comparator<T> comparator) {
        if (source == null || source.isEmpty() || source.stream().allMatch(Objects::isNull)) {
            return Collections.emptyList();
        }
        Comparator<T> cmp = comparator != null ? comparator : (o1, o2) -> 0;

        List<T> nodes = source.stream().filter(Objects::nonNull).collect(Collectors.toList());
        List<T> topNodes = nodes.stream().filter(n -> isEmpty(n.getParentCode())).sorted(cmp).collect(Collectors.toList());
        List<T> childNodes = nodes.stream().filter(n -> !isEmpty(n.getParentCode())).sorted(cmp).collect(Collectors.toList());

        Set<ID> codes = nodes.stream().map(BaseTreeCodeDTO::getCode).collect(Collectors.toSet());
        for (T node : nodes) {
            if (!isEmpty(node.getParentCode()) && !codes.contains(node.getParentCode())) {
                topNodes.add(node);
                childNodes.remove(node);
            }
        }
        topNodes.sort(cmp);
        if (childNodes.isEmpty()) {
            return topNodes;
        }
        Set<ID> assigned = new HashSet<>(childNodes.size());
        topNodes.forEach(top -> assembleChildByCode(top, assigned, childNodes));
        return topNodes;
    }

    private static <T extends BaseTreeCodeDTO<T, ID>, ID> void assembleChildByCode(T parent, Set<ID> assigned, List<T> children) {
        List<T> childList = new ArrayList<>();
        children.stream()
                .filter(c -> !assigned.contains(c.getCode()))
                .filter(c -> Objects.equals(c.getParentCode(), parent.getCode()))
                .forEach(c -> {
                    assigned.add(c.getCode());
                    assembleChildByCode(c, assigned, children);
                    childList.add(c);
                });
        parent.setChildren(childList.isEmpty() ? null : childList);
    }

    private static boolean isEmpty(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof CharSequence cs) {
            return cs.isEmpty();
        }
        if (value instanceof Collection<?> col) {
            return col.isEmpty();
        }
        return false;
    }
}
