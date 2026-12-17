package com.security.security.dto;

import com.security.security.entity.enumeration.WikiPageType;
import com.security.security.entity.enumeration.SecurityClassification;
import com.security.security.util.WikiSlugResolver;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WikiPageMetadataDto {
    private Long id;
    private String title;
    private String slug;
    private String workspaceId;
    private String tags;
    private WikiPageType pageType;
    private Integer version;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private List<String> links;
    private String departmentId;
    private String allowedRoles;
    private SecurityClassification securityClassification;

    private static final Pattern CODE_FENCE_PATTERN = Pattern.compile("(?s)```.*?```");
    private static final Pattern INLINE_CODE_PATTERN = Pattern.compile("`[^`\\n]+`");
    // Handles both [[slug|label]] and escaped-pipe Markdown table syntax [[slug\|label]]
    private static final Pattern WIKILINK_PATTERN = Pattern.compile("\\[\\[([^\\]|]+?)(?:\\\\?\\|[^\\]]+)?\\]\\]");

    public static List<String> extractLinks(String content) {
        if (content == null || content.isEmpty()) {
            return new ArrayList<>();
        }
        String sanitized = CODE_FENCE_PATTERN.matcher(content).replaceAll(" ");
        sanitized = INLINE_CODE_PATTERN.matcher(sanitized).replaceAll(" ");

        List<String> linksList = new ArrayList<>();
        Matcher matcher = WIKILINK_PATTERN.matcher(sanitized);
        while (matcher.find()) {
            String target = WikiSlugResolver.cleanRawTarget(matcher.group(1));
            if (!target.isEmpty()) {
                linksList.add(target);
            }
        }
        return linksList;
    }
}
