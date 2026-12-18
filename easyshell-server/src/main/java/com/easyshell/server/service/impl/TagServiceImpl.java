package com.easyshell.server.service.impl;

import com.easyshell.server.common.exception.BusinessException;
import com.easyshell.server.model.dto.TagRequest;
import com.easyshell.server.model.entity.AgentTag;
import com.easyshell.server.model.entity.Tag;
import com.easyshell.server.model.vo.TagVO;
import com.easyshell.server.repository.AgentTagRepository;
import com.easyshell.server.repository.TagRepository;
import com.easyshell.server.service.HostTagMemberships;
import com.easyshell.server.service.TagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class TagServiceImpl implements TagService {

    private static final int TAG_BATCH_SIZE = 500;

    private final TagRepository tagRepository;
    private final AgentTagRepository agentTagRepository;
    private final HostTagMemberships memberships;

    @Override
    @Transactional
    public TagVO create(TagRequest request) {
        if (tagRepository.existsByName(request.getName())) {
            throw new BusinessException(400, "Tag name already exists: " + request.getName());
        }

        Tag tag = new Tag();
        tag.setName(request.getName());
        tag.setColor(request.getColor());
        tag = tagRepository.save(tag);

        return toVO(tag, 0);
    }

    @Override
    @Transactional
    public TagVO update(Long id, TagRequest request) {
        Tag tag = tagRepository.lockById(id)
                .orElseThrow(() -> new BusinessException(404, "Tag not found"));

        if (!tag.getName().equals(request.getName()) && tagRepository.existsByName(request.getName())) {
            throw new BusinessException(400, "Tag name already exists: " + request.getName());
        }

        tag.setName(request.getName());
        tag.setColor(request.getColor());
        tag = tagRepository.save(tag);

        int agentCount = (int) agentTagRepository.countByTagId(id);
        return toVO(tag, agentCount);
    }

    @Override
    @Transactional
    public void delete(Long id) {
        memberships.deleteTag(id);
    }

    @Override
    public List<TagVO> findAll() {
        java.util.Map<Long, Integer> counts = new java.util.HashMap<>();
        for (Object[] row : agentTagRepository.countAllByTag()) {
            counts.put(((Number) row[0]).longValue(), ((Number) row[1]).intValue());
        }
        return tagRepository.findAll().stream()
                .map(t -> toVO(t, counts.getOrDefault(t.getId(), 0)))
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    public void addTagToAgent(Long tagId, String agentId) {
        addTagToAgent(tagId, agentId, null);
    }

    @Override
    @Transactional
    public void addTagToAgent(Long tagId, String agentId, String expectedName) {
        memberships.addById(agentId, tagId, expectedName);
    }

    @Override
    @Transactional
    public void removeTagFromAgent(Long tagId, String agentId) {
        memberships.removeById(agentId, tagId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<TagVO> getAgentTags(String agentId) {
        var ids = agentTagRepository.findByAgentId(agentId).stream().map(AgentTag::getTagId).toList();
        var result = new ArrayList<TagVO>(ids.size());
        for (int start = 0; start < ids.size(); start += TAG_BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + TAG_BATCH_SIZE, ids.size()));
            var byId = new HashMap<Long, TagVO>();
            for (var tag : tagRepository.findWithAgentCountsByIdIn(batch)) {
                byId.put(tag.getId(), new TagVO(tag.getId(), tag.getName(), tag.getColor(), (int) tag.getAgentCount()));
            }
            for (Long id : batch) {
                var tag = byId.get(id);
                if (tag != null) result.add(tag);
            }
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, List<TagVO>> getInventoryTags(Set<String> visibleAgentIds) {
        if (visibleAgentIds.isEmpty()) return Map.of();
        var tags = findAll().stream().collect(Collectors.toMap(TagVO::getId, tag -> tag));
        var ids = visibleAgentIds.stream().sorted().toList();
        var result = new LinkedHashMap<String, List<TagVO>>();
        var batchSize = 500;
        for (int start = 0; start < ids.size(); start += batchSize) {
            var batch = ids.subList(start, Math.min(start + batchSize, ids.size()));
            for (var link : agentTagRepository.findByAgentIdInOrderByAgentIdAscTagIdAsc(batch)) {
                var tag = tags.get(link.getTagId());
                if (tag != null) result.computeIfAbsent(link.getAgentId(), id -> new ArrayList<>()).add(tag);
            }
        }
        return result;
    }

    @Override
    public List<String> getAgentIdsByTagIds(List<Long> tagIds) {
        List<String> agentIds = new ArrayList<>();
        for (Long tagId : tagIds) {
            agentTagRepository.findByTagId(tagId)
                    .forEach(at -> agentIds.add(at.getAgentId()));
        }
        return agentIds.stream().distinct().collect(Collectors.toList());
    }

    private TagVO toVO(Tag tag, int agentCount) {
        return TagVO.builder()
                .id(tag.getId())
                .name(tag.getName())
                .color(tag.getColor())
                .agentCount(agentCount)
                .build();
    }
}
