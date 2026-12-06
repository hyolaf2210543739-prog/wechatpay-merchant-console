/**
 * ECharts 按需引入（企划书 12.7：组件按需，不整包引入）。
 *
 * 只注册「真正用到」的图表与组件 —— 目前全站只有仪表盘一条折线趋势图
 * （DashboardView 的 trendOption：line + grid + tooltip(axis) + legend + canvas）。
 *
 * 体积对照（vendor-echarts chunk，gzip）：
 *   Line+Bar+Pie + Title/Dataset/MarkLine/Grid/Tooltip/Legend → 180.89 kB
 *   下面这个最小集合                                        → 161.49 kB
 *
 * 新增图表时的扩展点（漏注册时 echarts 会在控制台报
 * "Series xxx is used but not imported"，图不渲染，但页面不崩）：
 *   - 柱状图 / 饼图：从 'echarts/charts' 再 import BarChart / PieChart 并加进 use([])；
 *   - 标题 / 数据集 / 标注线：从 'echarts/components' 再 import
 *     TitleComponent / DatasetComponent / MarkLineComponent 并加进 use([])。
 * tooltip 的 install 会自带 axisPointer，无需单独注册。
 */
import * as echarts from 'echarts/core'
import { LineChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([LineChart, GridComponent, TooltipComponent, LegendComponent, CanvasRenderer])

export { echarts }
export type { EChartsOption } from 'echarts'
export default echarts
