import { http } from './http'
import type { FileUploadVO } from './types'

/** 文件上传接口（2-2） */
export const filesApi = {
  /**
   * 上传拍品媒体（图片或视频）。
   * FormData 原样交给 axios：它会自动设置 multipart/form-data 并带上 boundary，
   * 手动指定 Content-Type 反而会丢 boundary 导致后端解析不到 part。
   * 鉴权头由 http.ts 拦截器统一注入，这里不关心。
   */
  upload(file: File) {
    const form = new FormData()
    form.append('file', file)
    return http.post<FileUploadVO>('/files/upload', form)
  },
}
