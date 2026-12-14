package cn.flying.service.file;

import cn.flying.dao.dto.File;
import cn.flying.dao.mapper.FileMapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import java.util.List;

/**
 * Abstraction bridging MyBatis-Plus {@code ServiceImpl} operations and {@link FileMapper}
 * so decomposed file collaborators preserve test spy hooks and mapper mocks without circular bean injection.
 */
public interface FileRepositoryGateway {

    /**
     * Loads a file record by primary key.
     */
    File getById(Long id);

    /**
     * Loads a single file record matching the given query wrapper.
     */
    File getOne(Wrapper<File> queryWrapper);

    /**
     * Lists file records matching the given query wrapper.
     */
    List<File> list(Wrapper<File> queryWrapper);

    /**
     * Counts file records matching the given query wrapper.
     */
    long count(Wrapper<File> queryWrapper);

    /**
     * Populates the given page with records matching the query wrapper.
     */
    void page(Page<File> page, Wrapper<File> queryWrapper);

    /**
     * Inserts a new file entity and returns true when persisted.
     */
    boolean save(File entity);

    /**
     * Updates file entities matching the given update wrapper and returns true on success.
     */
    boolean update(File entity, Wrapper<File> updateWrapper);

    /**
     * Deletes file entities matching the given wrapper and returns true on success.
     */
    boolean remove(Wrapper<File> wrapper);

    /**
     * Returns the backing {@link FileMapper} for custom mapper SQL calls.
     */
    FileMapper baseMapper();
}
