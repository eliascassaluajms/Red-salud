(() => {
  function monthDifference(start, date) {
    return (date.getFullYear() - start.getFullYear()) * 12 + date.getMonth() - start.getMonth();
  }

  function atAnchorMonth(start, monthOffset, anchorDay, minuteOfDay = null) {
    const target = new Date(start.getFullYear(), start.getMonth() + monthOffset, 1);
    const lastDay = new Date(target.getFullYear(), target.getMonth() + 1, 0).getDate();
    const day = Math.min(anchorDay, lastDay);
    const hour = minuteOfDay === null ? start.getHours() : Math.floor(minuteOfDay / 60);
    const minute = minuteOfDay === null ? start.getMinutes() : minuteOfDay % 60;
    return new Date(target.getFullYear(), target.getMonth(), day, hour, minute, 0, 0);
  }

  function isSameDay(a, b) {
    return a.getFullYear() === b.getFullYear() &&
      a.getMonth() === b.getMonth() &&
      a.getDate() === b.getDate();
  }

  function generate(visit, fromDate = new Date(), monthsAhead = 12) {
    const start = new Date(visit.startAt);
    if (Number.isNaN(start.getTime())) return [];
    const anchorDay = Number(visit.anchorDay) || start.getDate();
    const rule = visit.recurrence || { type: "once" };
    const currentOffset = monthDifference(start, fromDate);
    const finalOffset = Math.max(0, currentOffset + monthsAhead + 1);
    const candidates = [];

    function add(offset, slot = 0, minute = null) {
      if (offset < 0 || offset > finalOffset) return;
      const date = atAnchorMonth(start, offset, anchorDay, minute);
      if (date < start || date < fromDate) return;
      const occurrenceId = `${visit.id}:${date.getTime()}:${slot}`;
      candidates.push({ occurrenceId, date, slot, monthOffset: offset });
    }

    if (rule.type === "once") {
      if (start >= fromDate) {
        candidates.push({
          occurrenceId: `${visit.id}:${start.getTime()}:0`,
          date: start,
          slot: 0,
          monthOffset: 0
        });
      }
    } else if (rule.type === "monthly" && rule.mode === "interval") {
      const interval = Math.max(1, Number(rule.everyMonths) || 1);
      const firstIndex = Math.max(0, Math.floor(currentOffset / interval) - 1);
      for (let index = firstIndex; index * interval <= finalOffset; index++) {
        add(index * interval);
      }
    } else if (rule.type === "monthly" && rule.mode === "count") {
      const count = Math.min(8, Math.max(1, Number(rule.count) || 1));
      const firstOffset = Math.max(0, currentOffset - 1);
      const firstMinute = start.getHours() * 60 + start.getMinutes();
      const availableMinutes = Math.max(0, 1439 - firstMinute);
      const spacing = count > 1 ? Math.min(60, Math.floor(availableMinutes / (count - 1))) : 0;
      for (let offset = firstOffset; offset <= finalOffset; offset++) {
        for (let slot = 0; slot < count; slot++) {
          add(offset, slot, firstMinute + slot * spacing);
        }
      }
    } else if (rule.type === "annual") {
      const count = Math.min(12, Math.max(1, Number(rule.count) || 1));
      const firstYear = Math.max(0, Math.floor(currentOffset / 12) - 1);
      for (let year = firstYear; year * 12 <= finalOffset; year++) {
        for (let slot = 0; slot < count; slot++) {
          const monthInYear = Math.round(slot * 12 / count);
          add(year * 12 + monthInYear, slot);
        }
      }
    }

    return candidates.sort((a, b) => a.date - b.date || a.slot - b.slot);
  }

  self.VisitsSchedule = { generate, isSameDay };
})();
