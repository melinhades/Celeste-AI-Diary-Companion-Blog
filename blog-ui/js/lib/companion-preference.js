// 只接受明确选择。临时偏好过期后恢复本机的长期设置。
const CompanionPreference = {
    choose(saved, value, day) {
        if (value === 'listen_always') return { listen: true };
        if (value === 'listen_today' || value === 'short_today') {
            return { listen: saved.listen === true, today: value, day };
        }
        return {};
    },
    resolve(saved, day) {
        const temporary = saved.day === day && ['listen_today', 'short_today'].includes(saved.today);
        const value = temporary ? saved.today : saved.listen === true ? 'listen_always' : 'default';
        const style = value === 'short_today' ? 'short' : value.startsWith('listen_') ? 'listen' : 'default';
        return { value, style, temporary };
    }
};
if (typeof module !== 'undefined') module.exports = CompanionPreference;
