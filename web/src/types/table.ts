/** 虚拟表格列定义 */
export interface VirtualColumn {
  /** 对应行数据的字段名，同时用作插槽名 cell-<key> */
  key: string
  title: string
  /** 固定宽度（px）；不填则自适应剩余空间 */
  width?: number
  /** 自适应列的最小宽度 */
  minWidth?: number
  align?: 'left' | 'center' | 'right'
  /** 等宽数字（金额列） */
  mono?: boolean
  /** 单行省略 */
  ellipsis?: boolean
}
