import { describe, expect, it } from 'vitest'
import { energyColor, energyData, energyQuery, energyRange, scaled, shareOf, validEnergyReport, type EnergyReport } from '../src/energyHistory'

const report: EnergyReport = {
  from:0, to:40000, bucketMs:10000, totalEu:'1600', ranking:[],
  buckets:[
    {startedAt:0, ticks:200, eu:'1000', partial:false},
    {startedAt:10000, ticks:100, eu:'600', partial:true},
    {startedAt:20000, ticks:0, partial:true},
    {startedAt:30000, ticks:190, eu:'0', partial:false},
  ],
  series:[
    {key:'4', name:'EV', eu:['800','120',null,'0']},
    {key:'__other__', name:'其他', eu:['200','480',null,'0']},
  ],
}

describe('用电统计', () => {
  it('用各桶实际 tick 计算功率，缺口、部分观测和零耗电分开显示', () => {
    expect(energyData(report, 'power', false)).toEqual({
      totals:[5,6,null,0], series:[[4,1.2,null,0],[1,4.8,null,0]],
    })
    expect(energyData(report, 'energy', false).totals).toEqual([1000,600,null,0])
    for (const metric of ['power','energy'] as const) {
      expect(energyData(report, metric, true)).toEqual({
        totals:[100,100,null,0], series:[[80,20,null,0],[20,80,null,0]],
      })
    }
  })
  it('滚动窗口对齐已完成的时间桶，保留自定义范围和交叉筛选', () => {
    expect(energyRange(1, 4512345)).toEqual([900000,4500000])
    expect(energyRange([1, 50], 4512345)).toEqual([1, 50])
    expect(energyQuery([1,50], 'type', {
      voltage:{key:'-1', name:'未知电压'}, type:{key:'meta:36', name:'电炉'},
    })).toBe('/statistics/energy?from=1&to=50&groupBy=type&voltageTier=-1&machineTypeKey=meta%3A36')
  })
  it('拒绝序列错位和无效的能量整数', () => {
    expect(validEnergyReport(report)).toBeTruthy()
    expect(validEnergyReport({...report, buckets:report.buckets.slice(1)})).toBeFalsy()
    expect(validEnergyReport({...report, totalEu:'NaN'})).toBeFalsy()
  })
  it('全站有读数但分类未出现的时段不应携带有效 tick', () => {
    const buckets = report.buckets.map(bucket => ({...bucket, noMatch:bucket.ticks === 0}))
    expect(validEnergyReport({...report, buckets})).toBe(true)
    buckets[0].noMatch = true
    expect(validEnergyReport({...report, buckets})).toBe(false)
  })
  it('数值与颜色适用于大整数和细小占比', () => {
    expect(scaled('9223372036854775808','EU')).toBe('9.22 EEU')
    expect(scaled(999999,'EU/t')).toBe('1 MEU/t')
    expect(shareOf('2','100000')).toBe('<0.1%')
    expect(shareOf('0','0')).toBe('0.0%')
    expect(energyColor('voltage','4',true)).not.toBe(energyColor('voltage','5',true))
    expect(energyColor('type','meta:1',true)).not.toBe(energyColor('type','meta:2',true))
  })
})
