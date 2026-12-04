package io.dbguardian.core;

import io.dbguardian.runtime.ClusterRuntimeState;
import io.dbguardian.runtime.DataSourceRole;
import io.dbguardian.runtime.NodeRuntimeState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class GtidConsistencyInspector {

    private long maxAllowedLagSeconds;

    public boolean hasReplicationRisk(NodeRuntimeState nodeState) {
        return nodeState != null
                && nodeState.isAvailable()
                && DataSourceRole.SLAVE.equals(nodeState.getActiveRole())
                && (!nodeState.isReplicationHealthy() || nodeState.getReplicationLagSeconds() > maxAllowedLagSeconds);
    }

    public boolean exceedsLagLimit(long lagSeconds) {
        return lagSeconds > maxAllowedLagSeconds;
    }

    public boolean shouldBlockSlaveTraffic(ClusterRuntimeState runtimeState) {
        if (runtimeState == null) {
            return false;
        }
        for (NodeRuntimeState nodeState : runtimeState.getNodes()) {
            if (hasReplicationRisk(nodeState)) {
                return true;
            }
        }
        return false;
    }

    public String findBlockedSlaveId(ClusterRuntimeState runtimeState) {
        if (runtimeState == null) {
            return null;
        }
        for (NodeRuntimeState nodeState : runtimeState.getNodes()) {
            if (hasReplicationRisk(nodeState)) {
                return nodeState.getNodeId();
            }
        }
        return null;
    }

    public Set<String> detectExtraTransactions(String masterGtidSet, String slaveGtidSet) {
        if (isBlank(masterGtidSet) || isBlank(slaveGtidSet)) {
            return Collections.emptySet();
        }
        Set<String> masterEntries = parseTransactions(masterGtidSet);
        Set<String> slaveEntries = parseTransactions(slaveGtidSet);
        if (masterEntries.isEmpty() || slaveEntries.isEmpty()) {
            return Collections.emptySet();
        }
        Map<String, List<long[]>> masterRangesBySource = parseMySqlGtidRanges(masterEntries);
        Set<String> extra = new LinkedHashSet<String>();
        for (String slaveEntry : slaveEntries) {
            if (masterEntries.contains(slaveEntry)) {
                continue;
            }
            if (!isMySqlGtidEntryCovered(slaveEntry, masterRangesBySource)) {
                extra.add(slaveEntry);
            }
        }
        return extra;
    }

    public boolean hasExtraTransactions(String masterGtidSet, String slaveGtidSet) {
        return !detectExtraTransactions(masterGtidSet, slaveGtidSet).isEmpty();
    }

    public String describeExtraTransactions(Set<String> extraTransactions) {
        if (extraTransactions == null || extraTransactions.isEmpty()) {
            return "no_extra_gtid";
        }
        StringBuilder summary = new StringBuilder();
        int count = 0;
        for (String transaction : extraTransactions) {
            if (count++ >= 5) {
                break;
            }
            if (summary.length() > 0) {
                summary.append(",");
            }
            summary.append(transaction);
        }
        return summary.toString();
    }

    public void setMaxAllowedLagSeconds(long maxAllowedLagSeconds) {
        this.maxAllowedLagSeconds = Math.max(0L, maxAllowedLagSeconds);
    }

    private Map<String, List<long[]>> parseMySqlGtidRanges(Set<String> entries) {
        Map<String, List<long[]>> map = new LinkedHashMap<String, List<long[]>>();
        for (String entry : entries) {
            int firstColon = entry.indexOf(':');
            if (firstColon <= 0 || firstColon >= entry.length() - 1) {
                continue;
            }
            String sourceId = entry.substring(0, firstColon).trim().toLowerCase();
            List<long[]> intervals = parseIntervals(entry.substring(firstColon + 1));
            if (intervals == null) {
                continue;
            }
            List<long[]> existing = map.get(sourceId);
            if (existing == null) {
                existing = new ArrayList<long[]>();
                map.put(sourceId, existing);
            }
            existing.addAll(intervals);
        }
        return map;
    }

    private boolean isMySqlGtidEntryCovered(String slaveEntry, Map<String, List<long[]>> masterRangesBySource) {
        int firstColon = slaveEntry.indexOf(':');
        if (firstColon <= 0 || firstColon >= slaveEntry.length() - 1) {
            return false;
        }
        String sourceId = slaveEntry.substring(0, firstColon).trim().toLowerCase();
        List<long[]> masterIntervals = masterRangesBySource.get(sourceId);
        if (masterIntervals == null || masterIntervals.isEmpty()) {
            return false;
        }
        List<long[]> slaveIntervals = parseIntervals(slaveEntry.substring(firstColon + 1));
        if (slaveIntervals == null || slaveIntervals.isEmpty()) {
            return false;
        }
        for (long[] slaveRange : slaveIntervals) {
            if (!isRangeCovered(slaveRange[0], slaveRange[1], masterIntervals)) {
                return false;
            }
        }
        return true;
    }

    private boolean isRangeCovered(long start, long end, List<long[]> masterIntervals) {
        long cursor = start;
        while (cursor <= end) {
            boolean advanced = false;
            for (long[] mr : masterIntervals) {
                if (mr[0] <= cursor && mr[1] >= cursor) {
                    cursor = mr[1] + 1L;
                    advanced = true;
                    break;
                }
            }
            if (!advanced) {
                return false;
            }
        }
        return true;
    }

    private List<long[]> parseIntervals(String spec) {
        String[] tokens = spec.split(":");
        List<long[]> result = new ArrayList<long[]>();
        for (String token : tokens) {
            String trimmed = token == null ? "" : token.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int dash = trimmed.indexOf('-');
            try {
                if (dash < 0) {
                    long val = Long.parseLong(trimmed);
                    result.add(new long[]{val, val});
                } else {
                    long start = Long.parseLong(trimmed.substring(0, dash).trim());
                    long end = Long.parseLong(trimmed.substring(dash + 1).trim());
                    if (end < start) {
                        return null;
                    }
                    result.add(new long[]{start, end});
                }
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return result.isEmpty() ? null : result;
    }

    private Set<String> parseTransactions(String gtidSet) {
        if (isBlank(gtidSet)) {
            return Collections.emptySet();
        }
        Set<String> transactions = new LinkedHashSet<String>();
        String[] parts = gtidSet.split(",");
        for (String part : parts) {
            String normalized = part == null ? "" : part.trim();
            if (!normalized.isEmpty()) {
                transactions.add(normalized);
            }
        }
        return transactions;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
