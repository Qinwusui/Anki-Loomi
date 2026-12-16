package insights

import (
	"fmt"
	"strings"
)

// money formats cents without a float conversion or locale-dependent separators.
func money(cents int64) string {
	if cents < 0 {
		return "-" + money(-cents)
	}
	return fmt.Sprintf("%d.%02d", cents/100, cents%100)
}

// Preview is the exact ledger text sent to the provider, including any single-use details.
func (s Summary) Preview() string {
	var out strings.Builder
	scope := "个人"
	if s.Shared {
		scope = "共同"
	}
	period := "整月"
	if s.Current {
		period = "至今"
	}
	fmt.Fprintf(&out, "%s账本 %s %s（北京时间，本期%d天，上月对比期%d天）\n", scope, s.Month, period, s.Days, s.PreviousDays)
	for _, t := range s.Totals {
		fmt.Fprintf(&out, "\n%s 本期收入%s，支出%s，结余%s；上期收入%s，支出%s，结余%s。\n", t.Currency, money(t.Income), money(t.Expense), money(t.Balance), money(t.PreviousIncome), money(t.Previous), money(t.PreviousBalance))
		fmt.Fprintf(&out, "已排除转账%s、开户%s、分摊结清%s。\n", money(t.Transfer), money(t.Opening), money(t.Settlement))
		if s.Current {
			fmt.Fprintf(&out, "按当前日均速度预计全月支出%s。\n", money(t.Forecast))
		}
		if s.Shared {
			fmt.Fprintf(&out, "按操作人代付、双方均摊估算，报告发起人本期应收%s（负数为应付，未抵扣结清）。\n", money(t.Split))
		}
		for _, c := range t.Categories {
			fmt.Fprintf(&out, "%s 本期%d笔合计%s，均价%s，上期%d笔合计%s，均价%s，%s。", c.Category, c.Count, money(c.Expense), money(c.Average), c.PreviousCount, money(c.Previous), money(c.PreviousAverage), c.Driver)
			if c.LargeCount > 0 {
				fmt.Fprintf(&out, "其中%d笔超过本币种本期单笔支出中位数的3倍，合计%s。", c.LargeCount, money(c.LargeCents))
			}
			out.WriteByte('\n')
		}
	}
	if len(s.Details) > 0 {
		out.WriteString("\n本期收支明细\n")
		for _, d := range s.Details {
			kind := "支出"
			if d.Kind == "income" {
				kind = "收入"
			}
			fmt.Fprintf(&out, "%s %s %s %s %s\n", d.Date, d.Currency, money(d.Cents), kind, d.Category)
		}
	}
	return strings.TrimSpace(out.String())
}
